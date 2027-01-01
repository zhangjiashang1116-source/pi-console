package com.pi.console

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 网络 API：配网成功后，通过 WiFi HTTP 访问树莓派（获取状态、上传文件、电源控制）。
 */
object ApiClient {
    // 树莓派局域网地址（可通过蓝牙 hello 指令获取，默认这个）
    var baseUrl: String = "http://192.168.1.18"

    fun setHost(host: String) {
        baseUrl = if (host.startsWith("http")) host else "http://$host"
    }

    suspend fun getRealtime(): Map<String, Any?> = withContext(Dispatchers.IO) {
        try {
            val conn = URL("$baseUrl/api/system/realtime").openConnection() as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            jsonToMap(body)
        } catch (e: Exception) {
            emptyMap()
        }
    }

    suspend fun post(path: String, body: Map<String, Any?> = emptyMap()): Map<String, Any?> =
        withContext(Dispatchers.IO) {
            try {
                val conn = URL("$baseUrl$path").openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.setRequestProperty("Content-Type", "application/json")
                conn.doOutput = true
                val out = conn.outputStream
                out.write(JSONObject(body).toString().toByteArray())
                out.close()
                val resp = conn.inputStream.bufferedReader().readText()
                conn.disconnect()
                jsonToMap(resp)
            } catch (e: Exception) {
                mapOf("ok" to false, "error" to (e.message ?: "网络错误"))
            }
        }

    // 上传文件（multipart）
    suspend fun uploadFile(kind: String, fileName: String, data: ByteArray,
                           onProgress: (Int) -> Unit = {}): Map<String, Any?> =
        withContext(Dispatchers.IO) {
            try {
                val boundary = "----PiConsole${System.currentTimeMillis()}"
                val conn = URL("$baseUrl/api/upload/$kind").openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 10000
                conn.readTimeout = 60000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")

                val out: OutputStream = conn.outputStream
                val header = ("--$boundary\r\n" +
                        "Content-Disposition: form-data; name=\"file\"; filename=\"$fileName\"\r\n" +
                        "Content-Type: application/octet-stream\r\n\r\n").toByteArray()
                val footer = "\r\n--$boundary--\r\n".toByteArray()
                out.write(header)
                // 分块写，报告进度
                val chunk = 8192
                var sent = 0
                while (sent < data.size) {
                    val len = minOf(chunk, data.size - sent)
                    out.write(data, sent, len)
                    sent += len
                    onProgress((sent * 100 / data.size))
                }
                out.write(footer)
                out.flush()
                out.close()

                val resp = conn.inputStream.bufferedReader().readText()
                conn.disconnect()
                jsonToMap(resp)
            } catch (e: Exception) {
                mapOf("ok" to false, "error" to (e.message ?: "上传失败"))
            }
        }

    private fun jsonToMap(text: String): Map<String, Any?> {
        return try {
            val obj = JSONObject(text)
            val map = HashMap<String, Any?>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = obj.get(k)
            }
            map
        } catch (e: Exception) {
            emptyMap()
        }
    }
}
