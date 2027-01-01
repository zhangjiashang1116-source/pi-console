package com.pi.console

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*

class MainActivity : AppCompatActivity(), BluetoothManager.Listener {

    private lateinit var bt: BluetoothManager
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var statusJob: Job? = null

    // 视图引用
    private lateinit var connText: TextView
    private lateinit var btStatus: TextView
    private lateinit var cpuVal: TextView
    private lateinit var memVal: TextView
    private lateinit var diskVal: TextView
    private lateinit var tempText: TextView
    private lateinit var wifiList: LinearLayout
    private lateinit var deviceList: LinearLayout
    private lateinit var wifiSsid: EditText
    private lateinit var wifiPsk: EditText
    private lateinit var uploadProgress: ProgressBar
    private lateinit var uploadText: TextView
    private lateinit var resultText: TextView
    private val foundDevices = HashSet<String>()

    companion object {
        private const val REQ_BT_PERM = 1001
        private const val REQ_FILE = 1002
        private const val REQ_ENABLE_BT = 1003
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bt = BluetoothManager(this)
        bt.listener = this

        bindViews()
        setupListeners()

        // 检查并请求蓝牙权限
        if (!bt.hasPermissions()) {
            bt.requestPermissions(REQ_BT_PERM)
        }
    }

    private fun bindViews() {
        connText = findViewById(R.id.connText)
        btStatus = findViewById(R.id.btStatus)
        cpuVal = findViewById(R.id.cpuVal)
        memVal = findViewById(R.id.memVal)
        diskVal = findViewById(R.id.diskVal)
        tempText = findViewById(R.id.tempText)
        wifiList = findViewById(R.id.wifiList)
        deviceList = findViewById(R.id.deviceList)
        wifiSsid = findViewById(R.id.wifiSsid)
        wifiPsk = findViewById(R.id.wifiPsk)
        uploadProgress = findViewById(R.id.uploadProgress)
        uploadText = findViewById(R.id.uploadText)
        resultText = findViewById(R.id.resultText)
    }

    private fun setupListeners() {
        findViewById<Button>(R.id.btnScan).setOnClickListener {
            if (!bt.isEnabled()) {
                bt.enableBluetooth()
                return@setOnClickListener
            }
            if (!bt.hasPermissions()) {
                bt.requestPermissions(REQ_BT_PERM)
                return@setOnClickListener
            }
            wifiList.removeAllViews()
            deviceList.removeAllViews()
            foundDevices.clear()
            bt.startDiscovery()
        }

        findViewById<Button>(R.id.btnScanWifi).setOnClickListener {
            if (!bt.isConnected()) {
                toast("请先连接树莓派蓝牙")
                return@setOnClickListener
            }
            btStatus.text = "正在扫描 WiFi…"
            bt.send(mapOf("cmd" to "wifi-list"))
        }

        findViewById<Button>(R.id.btnConnectWifi).setOnClickListener {
            val ssid = wifiSsid.text.toString().trim()
            val psk = wifiPsk.text.toString()
            if (ssid.isEmpty()) { toast("请输入 WiFi 名称"); return@setOnClickListener }
            if (!bt.isConnected()) { toast("请先连接树莓派蓝牙"); return@setOnClickListener }
            btStatus.text = "正在连接 WiFi $ssid…"
            bt.send(mapOf("cmd" to "wifi-connect", "ssid" to ssid, "psk" to psk))
        }

        findViewById<Button>(R.id.btnUpload).setOnClickListener {
            pickFile("image")
        }
        findViewById<Button>(R.id.btnUploadVideo).setOnClickListener {
            pickFile("video")
        }
        findViewById<Button>(R.id.btnUploadAny).setOnClickListener {
            pickFile("cloud")
        }

        findViewById<Button>(R.id.btnReboot).setOnClickListener {
            sendPower("reboot")
        }
        findViewById<Button>(R.id.btnShutdown).setOnClickListener {
            sendPower("shutdown")
        }
        findViewById<Button>(R.id.btnCancelPower).setOnClickListener {
            sendPower("cancel-power")
        }

        findViewById<Button>(R.id.btnScreenMirror).setOnClickListener {
            bt.send(mapOf("cmd" to "screen", "mode" to "mirror"))
            resultText.text = "已设置复制模式"
        }
        findViewById<Button>(R.id.btnScreenExtend).setOnClickListener {
            bt.send(mapOf("cmd" to "screen", "mode" to "extend"))
            resultText.text = "已设置扩展模式"
        }
    }

    private fun pickFile(kind: String) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = when (kind) {
                "image" -> "image/*"
                "video" -> "video/*"
                else -> "*/*"
            }
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(intent, REQ_FILE)
    }

    private fun sendPower(action: String) {
        if (bt.isConnected()) {
            bt.send(mapOf("cmd" to action))
            resultText.text = "已下发 ${if (action == "reboot") "重启" else if (action == "shutdown") "关机" else "取消"} 指令"
        } else {
            // 走 WiFi
            scope.launch {
                val path = when (action) {
                    "reboot" -> "/api/system/reboot"
                    "shutdown" -> "/api/system/shutdown"
                    else -> "/api/system/cancel-shutdown"
                }
                val r = ApiClient.post(path)
                resultText.text = r["message"]?.toString() ?: r["error"]?.toString() ?: "已下发"
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE && resultCode == Activity.RESULT_OK) {
            data?.let { intent ->
                val uris = mutableListOf<Uri>()
                intent.data?.let { uris.add(it) }
                intent.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) {
                        clip.getItemAt(i).uri?.let { uris.add(it) }
                    }
                }
                // 简单起见，每次传第一个；也可遍历
                uris.forEach { uri -> uploadUri(uri) }
            }
        }
    }

    private fun uploadUri(uri: Uri) {
        scope.launch {
            try {
                val name = getFileName(uri)
                val bytes = contentResolver.openInputStream(uri)?.readBytes() ?: return@launch
                uploadProgress.visibility = View.VISIBLE
                uploadText.text = "上传 $name"
                val kind = "cloud"
                val r = ApiClient.uploadFile(kind, name, bytes) { pct ->
                    runOnUiThread { uploadProgress.progress = pct }
                }
                uploadText.text = if (r["ok"] == true || r["ok"] == null) "✅ $name 上传完成" else "❌ ${r["error"]}"
                uploadProgress.visibility = View.GONE
            } catch (e: Exception) {
                uploadText.text = "❌ 上传失败：${e.message}"
            }
        }
    }

    private fun getFileName(uri: Uri): String {
        val name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        return name.substringAfterLast('/').ifEmpty { "upload_${System.currentTimeMillis()}" }
    }

    // ---------- BluetoothManager.Listener ----------
    override fun onStatus(text: String) {
        btStatus.text = text
    }

    override fun onConnected(deviceId: String) {
        connText.text = "已连接 $deviceId"
        connText.setTextColor(ContextCompat.getColor(this, R.color.ok))
        // 连接后发 hello 确认
        bt.send(mapOf("cmd" to "hello"))
    }

    override fun onDisconnected() {
        connText.text = "未连接"
        connText.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
        stopStatusPoll()
    }

    override fun onResponse(resp: Map<String, Any?>) {
        when (resp["cmd"]) {
            "hello" -> {
                val id = resp["device_id"]?.toString() ?: resp["name"]?.toString() ?: ""
                if (id.isNotEmpty()) {
                    connText.text = "已连接 $id"
                    // 记录设备地址供后续 HTTP 使用
                }
            }
            "status" -> {
                updateStats(resp)
            }
            "wifi-list" -> {
                renderWifiList(resp["networks"] as? List<*>)
            }
            "wifi-connect" -> {
                val ok = resp["ok"] as? Boolean ?: false
                btStatus.text = if (ok) "✅ WiFi 连接成功" else "❌ ${resp["error"]}"
                if (ok) {
                    // 配网成功后启动 HTTP 状态轮询
                    startStatusPoll()
                }
            }
            "reboot", "shutdown", "cancel-power" -> {
                resultText.text = resp["message"]?.toString() ?: "指令已下发"
            }
        }
    }

    override fun onDeviceFound(device: BluetoothDevice, name: String?) {
        val addr = device.address ?: return
        // 去重
        if (foundDevices.contains(addr)) return
        foundDevices.add(addr)
        // 限制设备数量，避免"一大堆"导致卡顿
        if (foundDevices.size > 30) return

        val deviceName = name.orEmpty()
        // 如果名字以 PI- 开头，自动连接（树莓派）
        if (deviceName.startsWith("PI-")) {
            bt.connect(device)
            return
        }

        // 显示在列表（名称 + 地址），让用户点选
        val displayName = deviceName.ifEmpty { "(未命名)" }
        val tv = TextView(this)
        tv.text = "$displayName\n$addr"
        tv.setTextColor(ContextCompat.getColor(this, R.color.text_main))
        tv.textSize = 14f
        tv.setPadding(0, 10, 0, 10)
        tv.setOnClickListener {
            bt.connect(device)
        }
        deviceList.addView(tv)
    }

    private fun updateStats(resp: Map<String, Any?>) {
        val cpu = resp["cpu"] as? Number
        cpu?.let { cpuVal.text = "${it.toInt()}%" }
        val mem = resp["mem"] as? Map<*, *>
        mem?.let { m -> memVal.text = "${(m["percent"] as? Number)?.toInt() ?: 0}%" }
        val disk = resp["disk"] as? Map<*, *>
        disk?.let { d -> diskVal.text = "${(d["percent"] as? Number)?.toInt() ?: 0}%" }
        val temp = resp["temp"] as? Number
        temp?.let { tempText.text = "温度 ${it}°C" }
    }

    private fun renderWifiList(networks: List<*>?) {
        wifiList.removeAllViews()
        if (networks == null || networks.isEmpty()) {
            val tv = TextView(this)
            tv.text = "未扫描到 WiFi"
            tv.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
            wifiList.addView(tv)
            return
        }
        for (n in networks) {
            val m = n as? Map<*, *> ?: continue
            val ssid = m["ssid"]?.toString() ?: continue
            val tv = TextView(this)
            tv.text = ssid
            tv.setTextColor(ContextCompat.getColor(this, R.color.text_main))
            tv.textSize = 16f
            tv.setPadding(0, 12, 0, 12)
            tv.setOnClickListener {
                wifiSsid.setText(ssid)
            }
            wifiList.addView(tv)
        }
    }

    private fun startStatusPoll() {
        stopStatusPoll()
        statusJob = scope.launch {
            while (isActive) {
                val r = ApiClient.getRealtime()
                if (r.isNotEmpty()) {
                    updateStatsHttp(r)
                }
                delay(3000)
            }
        }
    }

    private fun updateStatsHttp(r: Map<String, Any?>) {
        (r["cpu_percent"] as? Number)?.let { cpuVal.text = "${it.toInt()}%" }
        (r["ram_percent"] as? Number)?.let { memVal.text = "${it.toInt()}%" }
        (r["disk_percent"] as? Number)?.let { diskVal.text = "${it.toInt()}%" }
        (r["cpu_temp"] as? Number)?.let { tempText.text = "温度 ${it}°C" }
    }

    private fun stopStatusPoll() {
        statusJob?.cancel()
        statusJob = null
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_BT_PERM) {
            if (grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                toast("蓝牙权限已授予")
            } else {
                toast("需要蓝牙权限才能连接树莓派")
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        bt.disconnect()
        scope.cancel()
    }
}
