package com.dincer552.tvremote

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object VmLogSender {
    private const val ENDPOINT = "https://signer.dinceryuksek.com/v1/diagnostics/logs"
    private val main = Handler(Looper.getMainLooper())

    fun send(context: Context, logText: String, callback: (Result<Int>) -> Unit) {
        val app = context.applicationContext
        Thread({
            val result = runCatching {
                val info = app.packageManager.getPackageInfo(app.packageName, 0)
                val versionCode = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
                val body = JSONObject()
                    .put("app_id", "tv-apk")
                    .put("package_name", app.packageName)
                    .put("version_name", info.versionName ?: "unknown")
                    .put("version_code", versionCode)
                    .put("android_version", Build.VERSION.RELEASE)
                    .put("device", JSONObject().put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL))
                    .put("source", "system_tools_manual_send")
                    .put("log_text", logText.takeLast(430_000))
                    .toString().toByteArray(Charsets.UTF_8)
                val connection = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("X-Diagnostics-App", "tv-apk")
                    setFixedLengthStreamingMode(body.size)
                }
                try {
                    connection.outputStream.use { it.write(body) }
                    val status = connection.responseCode
                    val response = (if (status in 200..299) connection.inputStream else connection.errorStream)
                        ?.bufferedReader()?.use { it.readText() }.orEmpty()
                    if (status !in 200..299) error("VM HTTP $status: ${response.take(250)}")
                    JSONObject(response).optInt("accepted_events", 0)
                } finally { connection.disconnect() }
            }
            main.post { callback(result) }
        }, "tv-vm-log-upload").apply { isDaemon = true; start() }
    }
}
