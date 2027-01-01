package com.pi.console

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.UUID

/**
 * 蓝牙 SPP 管理：搜索、连接树莓派（PI-XXXX），收发 JSON 行指令。
 * 协议与树莓派 bt_control.py 一致（每行 JSON，以 \n 结尾）。
 */
class BluetoothManager(private val activity: Activity) {

    companion object {
        // 树莓派 SPP 标准 UUID（与 bt_control.py 的 SPP_UUID 一致）
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        // 设备名前缀，用于过滤树莓派
        const val DEVICE_PREFIX = "PI-"
    }

    interface Listener {
        fun onStatus(text: String)
        fun onConnected(deviceId: String)
        fun onDisconnected()
        fun onResponse(resp: Map<String, Any?>)
        fun onDeviceFound(device: BluetoothDevice, name: String?)
    }

    var listener: Listener? = null
    private var socket: BluetoothSocket? = null
    private var reader: BufferedReader? = null
    private var writer: OutputStream? = null
    private var readJob: Job? = null
    private var scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        val bm = activity.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bm.adapter
    }

    // 权限（Android 12+ 用 BLUETOOTH_CONNECT/SCAN）
    fun requiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        } else {
            arrayOf(
                Manifest.permission.BLUETOOTH,
                Manifest.permission.BLUETOOTH_ADMIN,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        }
    }

    fun hasPermissions(): Boolean {
        return requiredPermissions().all {
            ContextCompat.checkSelfPermission(activity, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun requestPermissions(requestCode: Int) {
        ActivityCompat.requestPermissions(activity, requiredPermissions(), requestCode)
    }

    fun isEnabled(): Boolean = bluetoothAdapter?.isEnabled == true

    fun enableBluetooth() {
        if (bluetoothAdapter?.isEnabled == false) {
            activity.startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        }
    }

    // ---------- 扫描 ----------
    private var discoveryReceiver: BroadcastReceiver? = null

    @SuppressLint("MissingPermission")
    fun startDiscovery() {
        val adapter = bluetoothAdapter ?: return
        if (!hasPermissions()) return
        // 先列出已配对设备（优先，通常是树莓派；已配对设备 name 已缓存，可安全读取）
        adapter.bondedDevices.forEach { device ->
            val name = runCatching { device.name }.getOrNull()
            listener?.onDeviceFound(device, name)
        }
        // 取消旧的 receiver
        discoveryReceiver?.let { runCatching { activity.unregisterReceiver(it) } }
        // 注册发现广播
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        }
                        // 用广播自带的 EXTRA_NAME，避免在主线程调 device.name 触发 SDP 查询导致卡顿
                        val name = intent.getStringExtra(BluetoothDevice.EXTRA_NAME)
                        device?.let { listener?.onDeviceFound(it, name) }
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                        listener?.onStatus("搜索完成")
                    }
                }
            }
        }
        discoveryReceiver = receiver
        activity.registerReceiver(receiver, filter)
        // 如果正在扫描，先停止再开始（带延时避免失效）
        if (adapter.isDiscovering) adapter.cancelDiscovery()
        adapter.startDiscovery()
        listener?.onStatus("正在搜索蓝牙设备…")
    }

    // ---------- 连接 ----------
    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice) {
        scope.launch {
            try {
                listener?.onStatus("正在连接 ${device.name ?: device.address}…")
                socket?.close()
                val s = device.createRfcommSocketToServiceRecord(SPP_UUID)
                socket = s
                s.connect()
                reader = BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8))
                writer = s.outputStream
                listener?.onConnected(device.name ?: device.address)
                listener?.onStatus("已连接 ${device.name ?: device.address}")
                startReading()
            } catch (e: Exception) {
                listener?.onStatus("连接失败：${e.message}")
                disconnect()
            }
        }
    }

    private fun startReading() {
        readJob = scope.launch {
            val r = reader ?: return@launch
            try {
                while (isActive) {
                    val line = r.readLine() ?: break
                    if (line.isNotBlank()) {
                        parseResponse(line)
                    }
                }
            } catch (e: Exception) {
                // 断开
            }
            withContext(Dispatchers.Main) {
                listener?.onDisconnected()
            }
        }
    }

    private suspend fun parseResponse(line: String) {
        try {
            val resp = org.json.JSONObject(line)
            val map = HashMap<String, Any?>()
            val keys = resp.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = resp.get(k)
            }
            withContext(Dispatchers.Main) {
                listener?.onResponse(map)
            }
        } catch (e: Exception) {
            // 非 JSON，忽略
        }
    }

    // ---------- 发送 ----------
    fun send(command: Map<String, Any?>) {
        scope.launch {
            try {
                val json = org.json.JSONObject(command).toString() + "\n"
                writer?.write(json.toByteArray(Charsets.UTF_8))
                writer?.flush()
            } catch (e: Exception) {
                listener?.onStatus("发送失败：${e.message}")
            }
        }
    }

    // ---------- 断开 ----------
    fun disconnect() {
        readJob?.cancel()
        try { reader?.close() } catch (_: Exception) {}
        try { writer?.close() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        reader = null
        writer = null
    }

    fun isConnected(): Boolean = socket?.isConnected == true
}
