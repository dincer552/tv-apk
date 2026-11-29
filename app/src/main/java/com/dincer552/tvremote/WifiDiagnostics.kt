package com.dincer552.tvremote

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/**
 * Persistent, privacy-conscious diagnostics for Samsung TV Wi-Fi sessions.
 * Tokens, authorization headers, WebSocket URLs and key payloads are never stored.
 */
class WifiDiagnostics(
    context: Context,
    private val onChanged: () -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("wifi_connection_diagnostics_v1", Context.MODE_PRIVATE)
    private val connectivity = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val lock = Any()
    private val maxEvents = 500
    private var networkMonitorStarted = false
    private var lastNetworkSignature = ""

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            record("network_available", "INFO", "Android varsayılan ağ bağlantısı kullanılabilir oldu.",
                details = currentNetworkDetails())
        }

        override fun onLost(network: Network) {
            record("network_lost", "WARN", "Android varsayılan ağ bağlantısı kayboldu.",
                details = JSONObject().put("network", network.toString()))
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val details = capabilitiesDetails(caps)
            val signature = details.toString()
            synchronized(lock) {
                if (signature == lastNetworkSignature) return
                lastNetworkSignature = signature
            }
            record("network_capabilities_changed", "INFO", "Ağ yetenekleri değişti.", details = details)
        }

        override fun onUnavailable() {
            record("network_unavailable", "ERROR", "Android varsayılan ağ bağlantısı bulunamadı.")
        }
    }

    fun startNetworkMonitoring() {
        synchronized(lock) {
            if (networkMonitorStarted) return
            networkMonitorStarted = true
        }
        try {
            connectivity.registerDefaultNetworkCallback(networkCallback)
            record("network_monitor_started", "INFO", "Android ağ olayları izlenmeye başladı.",
                details = currentNetworkDetails())
        } catch (error: Exception) {
            record("network_monitor_failed", "WARN", "Ağ izleyicisi başlatılamadı.",
                details = exceptionDetails(error))
        }
    }

    fun stopNetworkMonitoring() {
        synchronized(lock) {
            if (!networkMonitorStarted) return
            networkMonitorStarted = false
        }
        runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
    }

    fun record(
        event: String,
        level: String = "INFO",
        message: String,
        host: String? = null,
        sessionId: Long? = null,
        attempt: Int? = null,
        tokenPresent: Boolean? = null,
        details: JSONObject? = null
    ) {
        val item = JSONObject()
            .put("timestamp", Instant.now().toString())
            .put("epochMillis", System.currentTimeMillis())
            .put("elapsedRealtimeMs", SystemClock.elapsedRealtime())
            .put("level", level)
            .put("event", event)
            .put("message", redactSecrets(message))
        host?.let { item.put("tvHost", redactSecrets(it)) }
        sessionId?.let { item.put("sessionId", it) }
        attempt?.let { item.put("attempt", it) }
        tokenPresent?.let { item.put("savedTokenPresent", it) }
        details?.let { item.put("details", sanitizeObject(JSONObject(details.toString()))) }

        synchronized(lock) {
            val old = runCatching { JSONArray(prefs.getString(KEY_EVENTS, "[]") ?: "[]") }.getOrDefault(JSONArray())
            val next = JSONArray()
            val start = (old.length() - maxEvents + 1).coerceAtLeast(0)
            for (i in start until old.length()) {
                runCatching { next.put(old.getJSONObject(i)) }
            }
            next.put(item)
            prefs.edit().putString(KEY_EVENTS, next.toString()).apply()
        }
        onChanged()
    }

    fun eventCount(): Int = synchronized(lock) {
        runCatching { JSONArray(prefs.getString(KEY_EVENTS, "[]") ?: "[]").length() }.getOrDefault(0)
    }

    fun recentEvents(limit: Int = 12): List<JSONObject> = synchronized(lock) {
        val array = runCatching { JSONArray(prefs.getString(KEY_EVENTS, "[]") ?: "[]") }.getOrDefault(JSONArray())
        val start = (array.length() - limit.coerceAtLeast(1)).coerceAtLeast(0)
        (start until array.length()).mapNotNull { index ->
            runCatching { JSONObject(array.getJSONObject(index).toString()) }.getOrNull()
        }.reversed()
    }

    fun clear() {
        synchronized(lock) { prefs.edit().remove(KEY_EVENTS).apply() }
        record("diagnostics_cleared", "INFO", "Kullanıcı tanılama günlüğünü temizledi.")
    }

    fun exportJson(tvHost: String?, savedTokenPresent: Boolean, savedTokenRejected: Boolean): String {
        val events = synchronized(lock) {
            runCatching { JSONArray(prefs.getString(KEY_EVENTS, "[]") ?: "[]") }.getOrDefault(JSONArray())
        }
        val root = JSONObject()
            .put("format", "tv-remote-wifi-diagnostics")
            .put("schemaVersion", 1)
            .put("exportedAt", Instant.now().toString())
            .put("appPackage", appContext.packageName)
            .put("androidVersion", Build.VERSION.RELEASE)
            .put("androidSdk", Build.VERSION.SDK_INT)
            .put("deviceManufacturer", Build.MANUFACTURER)
            .put("deviceModel", Build.MODEL)
            .put("tvHost", tvHost ?: JSONObject.NULL)
            .put("savedTokenPresent", savedTokenPresent)
            .put("savedTokenRejected", savedTokenRejected)
            .put("eventCount", events.length())
            .put("networkNow", currentNetworkDetails())
            .put("events", events)
            .put("privacyNote", "No pairing token, authorization header, WebSocket URL or remote key payload is included.")
        return root.toString(2)
    }

    fun currentNetworkDetails(): JSONObject {
        val network = runCatching { connectivity.activeNetwork }.getOrNull()
            ?: return JSONObject().put("activeNetwork", false)
        val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull()
            ?: return JSONObject().put("activeNetwork", true).put("capabilitiesAvailable", false)
        return capabilitiesDetails(caps).put("activeNetwork", true)
    }

    private fun capabilitiesDetails(caps: NetworkCapabilities): JSONObject {
        return JSONObject()
            .put("wifi", caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
            .put("cellular", caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
            .put("ethernet", caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            .put("internetCapability", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
            .put("validated", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            .put("metered", !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }

    private fun sanitizeObject(source: JSONObject): JSONObject {
        val clean = JSONObject()
        val keys = source.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val normalized = key.lowercase()
            val value = source.opt(key)
            val safeValue = when {
                normalized in setOf("token", "access_token", "refresh_token", "authorization", "bearer", "password", "tokenvalue") ->
                    "<redacted>"
                value is JSONObject -> sanitizeObject(value)
                value is JSONArray -> sanitizeArray(value)
                value is String -> redactSecrets(value)
                else -> value
            }
            clean.put(key, safeValue)
        }
        return clean
    }

    private fun sanitizeArray(source: JSONArray): JSONArray {
        val clean = JSONArray()
        for (i in 0 until source.length()) {
            val value = source.opt(i)
            clean.put(when (value) {
                is JSONObject -> sanitizeObject(value)
                is JSONArray -> sanitizeArray(value)
                is String -> redactSecrets(value)
                else -> value
            })
        }
        return clean
    }

    private fun redactSecrets(value: String): String {
        return value
            .replace(Regex("""(?i)(token=)[^&\s"']+"""), "\$1<redacted>")
            .replace(Regex("(?i)(authorization\\s*[:=]\\s*)(bearer\\s+)?[^\\s,;]+"), "\$1<redacted>")
    }

    companion object {
        private const val KEY_EVENTS = "events"

        fun exceptionDetails(error: Throwable): JSONObject =
            JSONObject()
                .put("exceptionClass", error.javaClass.name)
                .put("exceptionMessage", error.message?.let {
                    it.replace(Regex("""(?i)(token=)[^&\s"']+"""), "\$1<redacted>")
                } ?: "")
    }
}
