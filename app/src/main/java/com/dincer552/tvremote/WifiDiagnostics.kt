package com.dincer552.tvremote

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.net.wifi.WifiManager
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import java.io.File
import java.util.ArrayDeque

/**
 * Persistent, privacy-conscious diagnostics for Samsung TV Wi-Fi sessions.
 * Pairing tokens, authorization headers, cookies, WebSocket URLs and remote-key
 * payloads are never recorded. A dedicated Wi-Fi Network is tracked separately
 * from Android's default (internet) network so local TV traffic is not misrouted
 * to mobile data when Android changes its default route.
 */
class WifiDiagnostics(
    context: Context,
    @Volatile private var onChanged: () -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("wifi_connection_diagnostics_v1", Context.MODE_PRIVATE)
    private val connectivity = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val power = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val lock = Any()
    private val maxRecentEvents = 1200
    private val sequence = AtomicLong(0)
    private val recentCache = ArrayDeque<JSONObject>()
    private val dailyLogStore = DailyLogStore(File(appContext.filesDir, "daily-logs"))
    private var networkMonitorStarted = false
    private var defaultCallbackRegistered = false
    private var wifiCallbackRegistered = false
    private val lastSignatures = mutableMapOf<String, String>()

    init {
        // Read and migrate the old preference archive off the main thread.
        // DailyLogStore queues this task before the app's new events.
        dailyLogStore.migrateLegacy(
            loadRecords = {
                val legacy = JSONArray(prefs.getString(KEY_EVENTS, "[]") ?: "[]")
                val records = mutableListOf<DailyLogRecord>()
                for (i in 0 until legacy.length()) {
                    val event = legacy.optJSONObject(i) ?: continue
                    val epoch = event.optLong("epochMillis", 0L).takeIf { it > 0L }
                        ?: runCatching { Instant.parse(event.optString("timestamp")).toEpochMilli() }
                            .getOrDefault(System.currentTimeMillis())
                    event.put("epochMillis", epoch)
                    records += DailyLogRecord(
                        jsonLine = event.toString(),
                        epochMillis = epoch,
                        level = event.optString("level", "INFO")
                    )
                }
                records
            },
            onComplete = { result ->
                result.onSuccess { migratedRecords ->
                    synchronized(lock) {
                        val liveEvents = recentCache.toList()
                        recentCache.clear()
                        (migratedRecords.mapNotNull { record ->
                            runCatching { JSONObject(record.jsonLine) }.getOrNull()
                        } + liveEvents).takeLast(maxRecentEvents).forEach { event ->
                            recentCache.addLast(JSONObject(event.toString()))
                        }
                        val migratedSequence = migratedRecords.maxOfOrNull { record ->
                            runCatching { JSONObject(record.jsonLine).optLong("sequence", 0L) }.getOrDefault(0L)
                        } ?: 0L
                        sequence.updateAndGet { current -> maxOf(current, migratedSequence) }
                    }
                    prefs.edit().remove(KEY_EVENTS).apply()
                }
            }
        )
    }

    @Volatile private var wifiNetwork: Network? = null
    @Volatile private var wifiNetworkObserver: ((Boolean) -> Unit)? = null

    fun setWifiNetworkObserver(observer: (Boolean) -> Unit) {
        wifiNetworkObserver = observer
    }

    private val defaultNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            record("default_network_available", "INFO", "Android varsayılan internet ağı kullanılabilir oldu.",
                details = JSONObject().put("network", network.toString()).put("networkHandle", network.networkHandle)
                    .put("networkNow", currentNetworkDetails()))
        }

        override fun onLost(network: Network) {
            record("default_network_lost", "WARN", "Android varsayılan ağı kayboldu (bu tek başına Wi-Fi kaybını kanıtlamaz).",
                details = JSONObject().put("network", network.toString()).put("networkHandle", network.networkHandle)
                    .put("wifiNetworkStillAvailable", wifiNetwork != null)
                    .put("networkNow", currentNetworkDetails()))
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            recordIfChanged("default:${network.networkHandle}", "default_network_capabilities_changed",
                "Android varsayılan ağ yetenekleri değişti.",
                capabilitiesDetails(caps).put("network", network.toString()).put("networkHandle", network.networkHandle))
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            record("default_network_link_properties", "DEBUG", "Varsayılan ağın IP/yönlendirme bilgileri değişti.",
                details = linkPropertiesDetails(network, linkProperties))
        }

        override fun onUnavailable() {
            record("default_network_unavailable", "ERROR", "Android varsayılan internet ağı kullanılamıyor.",
                details = currentNetworkDetails())
        }
    }

    private val wifiNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            wifiNetwork = network
            wifiNetworkObserver?.invoke(true)
            record("wifi_network_available", "INFO", "Yerel Wi-Fi ağı kullanılabilir oldu.",
                details = JSONObject().put("network", network.toString()).put("networkHandle", network.networkHandle)
                    .put("networkNow", currentNetworkDetails()))
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            wifiNetwork = network
            recordIfChanged("wifi:${network.networkHandle}", "wifi_network_capabilities_changed",
                "Wi-Fi ağ yetenekleri değişti.",
                capabilitiesDetails(caps).put("network", network.toString()).put("networkHandle", network.networkHandle)
                    .put("isDefaultNetwork", runCatching { connectivity.activeNetwork == network }.getOrDefault(false)))
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            wifiNetwork = network
            record("wifi_network_link_properties", "INFO", "Wi-Fi IP, ağ geçidi veya DNS bilgileri değişti.",
                details = linkPropertiesDetails(network, linkProperties))
        }

        override fun onLost(network: Network) {
            val wasTracked = synchronized(lock) {
                if (wifiNetwork == network) {
                    wifiNetwork = null
                    true
                } else false
            }
            record("wifi_network_lost", "ERROR", "Android Wi-Fi ağı kayboldu.",
                details = JSONObject().put("network", network.toString()).put("networkHandle", network.networkHandle)
                    .put("wasTrackedWifiNetwork", wasTracked).put("networkNow", currentNetworkDetails()))
            if (wasTracked) wifiNetworkObserver?.invoke(false)
        }

        override fun onUnavailable() {
            record("wifi_network_unavailable", "ERROR", "Android Wi-Fi ağı bulunamadı.")
        }
    }

    fun setOnChanged(listener: () -> Unit) { onChanged = listener }

    fun startNetworkMonitoring() {
        synchronized(lock) {
            if (networkMonitorStarted) return
            networkMonitorStarted = true
        }
        try {
            connectivity.registerDefaultNetworkCallback(defaultNetworkCallback)
            defaultCallbackRegistered = true
            connectivity.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                wifiNetworkCallback
            )
            wifiCallbackRegistered = true
            val active = runCatching { connectivity.activeNetwork }.getOrNull()
            if (active != null) {
                val caps = runCatching { connectivity.getNetworkCapabilities(active) }.getOrNull()
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                    wifiNetwork = active
                    wifiNetworkObserver?.invoke(true)
                }
            }
            record("network_monitor_started", "INFO", "Varsayılan ağ ve Wi-Fi ağı ayrı ayrı izlenmeye başladı.",
                details = currentNetworkDetails())
        } catch (error: Exception) {
            record("network_monitor_failed", "ERROR", "Android ağ izleyicilerinden biri başlatılamadı.",
                details = exceptionDetails(error).put("networkNow", currentNetworkDetails()))
        }
    }

    fun stopNetworkMonitoring() {
        synchronized(lock) {
            if (!networkMonitorStarted) return
            networkMonitorStarted = false
        }
        if (defaultCallbackRegistered) runCatching { connectivity.unregisterNetworkCallback(defaultNetworkCallback) }
        if (wifiCallbackRegistered) runCatching { connectivity.unregisterNetworkCallback(wifiNetworkCallback) }
        defaultCallbackRegistered = false
        wifiCallbackRegistered = false
        wifiNetwork = null
    }

    /** The network-specific socket factory must be used for all local TV traffic. */
    fun currentWifiNetwork(): Network? = wifiNetwork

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
        val nowWall = System.currentTimeMillis()
        val nowElapsed = SystemClock.elapsedRealtime()
        val safeDetails = details?.let { sanitizeObject(JSONObject(it.toString())) } ?: JSONObject()
        if (level == "WARN" || level == "ERROR") {
            if (!safeDetails.has("networkSnapshot")) safeDetails.put("networkSnapshot", currentNetworkDetails())
            safeDetails.put("powerSnapshot", powerDetails())
        }
        val item = JSONObject()
            .put("sequence", sequence.incrementAndGet())
            .put("timestamp", Instant.ofEpochMilli(nowWall).toString())
            .put("epochMillis", nowWall)
            .put("elapsedRealtimeMs", nowElapsed)
            .put("level", level)
            .put("event", event)
            .put("message", redactSecrets(message))
            .put("processId", Process.myPid())
            .put("thread", Thread.currentThread().name)
        host?.let { item.put("tvHost", redactSecrets(it)) }
        sessionId?.let { item.put("sessionId", it) }
        attempt?.let { item.put("attempt", it) }
        tokenPresent?.let { item.put("savedTokenPresent", it) }
        if (safeDetails.length() > 0) item.put("details", safeDetails)

        synchronized(lock) {
            if (recentCache.size >= maxRecentEvents) recentCache.removeFirst()
            recentCache.addLast(JSONObject(item.toString()))
            prefs.edit()
                .putLong(KEY_TOTAL_EVENTS, prefs.getLong(KEY_TOTAL_EVENTS, 0L) + 1L)
                .apply()
        }
        dailyLogStore.append(DailyLogRecord(item.toString(), nowWall, level))
        onChanged()
    }

    private fun recordIfChanged(key: String, event: String, message: String, details: JSONObject) {
        val signature = details.toString()
        synchronized(lock) {
            if (lastSignatures[key] == signature) return
            lastSignatures[key] = signature
        }
        record(event, "INFO", message, details = details)
    }

    fun eventCount(): Int = synchronized(lock) { recentCache.size }

    fun recentEvents(limit: Int = 12): List<JSONObject> = synchronized(lock) {
        recentCache.toList().takeLast(limit.coerceAtLeast(1)).mapNotNull { event ->
            runCatching { JSONObject(event.toString()) }.getOrNull()
        }.reversed()
    }

    fun availableLogDays(): List<DailyLogDay> = dailyLogStore.listDays()

    fun readLogDay(date: String): Sequence<String> = dailyLogStore.readDayLines(date)

    fun flushDailyLogs(timeoutMillis: Long = 10_000): Boolean = dailyLogStore.awaitIdle(timeoutMillis)

    fun clear() {
        synchronized(lock) {
            recentCache.clear()
            prefs.edit().remove(KEY_EVENTS).putLong(KEY_TOTAL_EVENTS, 0L).apply()
            sequence.set(0)
            lastSignatures.clear()
        }
        dailyLogStore.clear()
        record("diagnostics_cleared", "INFO", "Kullanıcı tanılama günlüğünü temizledi.")
    }

    fun exportJson(tvHost: String?, savedTokenPresent: Boolean, savedTokenRejected: Boolean): String {
        val events = JSONArray()
        synchronized(lock) {
            recentCache.forEach { event -> events.put(JSONObject(event.toString())) }
        }
        val storedTotalBeforeExport = prefs.getLong(KEY_TOTAL_EVENTS, events.length().toLong())
        val totalEventsSinceClear = maxOf(storedTotalBeforeExport, events.length().toLong())
        val countsByEvent = JSONObject()
        val countsByLevel = JSONObject()
        val failures = JSONArray()
        val wifiTransitions = JSONArray()
        val sessionEvents = linkedMapOf<Long, MutableList<JSONObject>>()
        for (i in 0 until events.length()) {
            val event = events.optJSONObject(i) ?: continue
            val name = event.optString("event", "unknown")
            val level = event.optString("level", "INFO")
            countsByEvent.put(name, countsByEvent.optInt(name) + 1)
            countsByLevel.put(level, countsByLevel.optInt(level) + 1)
            if (level == "WARN" || level == "ERROR") failures.put(event)
            if (name.contains("network") || name.contains("wifi")) wifiTransitions.put(event)
            val sessionId = event.optLong("sessionId", -1L)
            if (sessionId >= 0L) sessionEvents.getOrPut(sessionId) { mutableListOf() }.add(event)
        }
        val sessions = JSONArray()
        sessionEvents.forEach { (sessionId, items) ->
            val typeCounts = JSONObject()
            val attemptIds = JSONArray()
            items.forEach { item ->
                val name = item.optString("event")
                typeCounts.put(name, typeCounts.optInt(name) + 1)
                val attemptId = item.optJSONObject("details")?.optLong("attemptId", -1L) ?: -1L
                if (attemptId > 0L && (0 until attemptIds.length()).none { attemptIds.optLong(it) == attemptId }) {
                    attemptIds.put(attemptId)
                }
            }
            sessions.put(JSONObject()
                .put("sessionId", sessionId)
                .put("firstEventAt", items.firstOrNull()?.optString("timestamp") ?: JSONObject.NULL)
                .put("lastEventAt", items.lastOrNull()?.optString("timestamp") ?: JSONObject.NULL)
                .put("eventCount", items.size)
                .put("attemptIds", attemptIds)
                .put("eventsByType", typeCounts)
                .put("channelConnectedCount", typeCounts.optInt("channel_connected"))
                .put("webSocketFailureCount", typeCounts.optInt("websocket_failure"))
                .put("reconnectCount", typeCounts.optInt("reconnect_scheduled")))
        }
        val findings = JSONArray()
        val defaultLosses = countsByEvent.optInt("default_network_lost")
        val wifiLosses = countsByEvent.optInt("wifi_network_lost")
        if (defaultLosses > 0) findings.put(JSONObject()
            .put("code", if (wifiLosses == 0) "DEFAULT_NETWORK_SWITCH" else "NETWORK_AND_WIFI_LOSS")
            .put("count", defaultLosses)
            .put("severity", "INFO")
            .put("explanation", if (wifiLosses == 0)
                "Android varsayılan internet ağı değişmiş; saklanan olaylarda gerçek Wi-Fi ağ kaybı görülmemiş."
            else "Varsayılan ağ değişimleriyle birlikte gerçek Wi-Fi kayıpları da kaydedilmiş."))
        if (wifiLosses > 0) findings.put(JSONObject()
            .put("code", "WIFI_NETWORK_LOSS").put("count", wifiLosses).put("severity", "ERROR")
            .put("explanation", "Android doğrudan Wi-Fi ağının kaybolduğunu bildirmiş."))
        val handshakeTimeouts = countsByEvent.optInt("token_handshake_timeout")
        if (handshakeTimeouts > 0) findings.put(JSONObject()
            .put("code", "SAMSUNG_CHANNEL_HANDSHAKE_TIMEOUT").put("count", handshakeTimeouts).put("severity", "WARN")
            .put("explanation", "WebSocket açılmış ancak Samsung ms.channel.connect olayı zamanında gelmemiş."))
        val tvTimeouts = countsByEvent.optInt("tv_channel_timeout")
        if (tvTimeouts > 0) findings.put(JSONObject()
            .put("code", "SAMSUNG_CHANNEL_TIMEOUT_EVENT").put("count", tvTimeouts).put("severity", "WARN")
            .put("explanation", "Televizyon ms.channel.timeOut olayı göndermiş."))
        val reservedCloseCount = (0 until failures.length()).count { index ->
            failures.optJSONObject(index)?.optJSONObject("details")?.optBoolean("peerReservedCloseCode1005") == true
        }
        if (reservedCloseCount > 0) findings.put(JSONObject()
            .put("code", "PEER_RESERVED_CLOSE_CODE_1005").put("count", reservedCloseCount).put("severity", "WARN")
            .put("explanation", "WebSocket tarafında 1005 ayrılmış kapanış koduyla ilişkili ProtocolException görülmüş."))
        val duplicateRetries = countsByEvent.optInt("reconnect_duplicate_suppressed")
        if (duplicateRetries > 0) findings.put(JSONObject()
            .put("code", "DUPLICATE_RECONNECT_SUPPRESSED").put("count", duplicateRetries).put("severity", "INFO")
            .put("explanation", "Aynı hata için yinelenen yeniden bağlanma isteği engellenmiş."))
        val first = events.optJSONObject(0)?.optString("timestamp")
        val last = events.optJSONObject(events.length() - 1)?.optString("timestamp")
        val context = JSONObject()
            .put("packageName", appContext.packageName)
            .put("versionName", runCatching {
                appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
            }.getOrNull() ?: JSONObject.NULL)
            .put("androidVersion", Build.VERSION.RELEASE)
            .put("androidSdk", Build.VERSION.SDK_INT)
            .put("deviceManufacturer", Build.MANUFACTURER)
            .put("deviceModel", Build.MODEL)
            .put("processId", Process.myPid())
            .put("power", powerDetails())
        val root = JSONObject()
            .put("format", "tv-remote-wifi-diagnostics")
            .put("schemaVersion", 2)
            .put("exportedAt", Instant.now().toString())
            .put("app", context)
            .put("tvHost", tvHost ?: JSONObject.NULL)
            .put("pairing", JSONObject()
                .put("savedTokenPresent", savedTokenPresent)
                .put("savedTokenRejected", savedTokenRejected)
                .put("tokenValueExported", false))
            .put("networkNow", currentNetworkDetails())
            .put("summary", JSONObject()
                .put("storedEventCount", events.length())
                .put("totalEventsSinceClear", totalEventsSinceClear)
                .put("eventCounterReconciled", storedTotalBeforeExport < events.length())
                .put("oldestStoredEventAt", first ?: JSONObject.NULL)
                .put("newestStoredEventAt", last ?: JSONObject.NULL)
                .put("eventsByLevel", countsByLevel)
                .put("eventsByType", countsByEvent)
                .put("warningAndErrorCount", failures.length())
                .put("networkEventCount", wifiTransitions.length())
                .put("archiveMode", "daily-jsonl")
                .put("localRetentionDays", 7)
                .put("sessionCount", sessions.length())
                .put("detectedPatternCount", findings.length())
                .put("truncated", totalEventsSinceClear > events.length()))
            .put("detectedPatterns", findings)
            .put("sessions", sessions)
            .put("events", events)
            .put("privacyNote", "Pairing tokens, authorization headers, cookies, WebSocket URLs and remote-key payloads are not exported. Local network interface and route details are included to diagnose TV reachability.")
        // Compact (non-pretty) JSON and no duplicated sub-arrays keep the UTF-8
        // upload small; text is bounded below so a large log history cannot
        // freeze the UI or oversize the ticket request.
        val maxExportBytes = 300 * 1024
        var droppedEvents = 0
        fun exportBytes(): ByteArray = root.toString().toByteArray(Charsets.UTF_8)
        while (exportBytes().size > maxExportBytes) {
            val removed = when {
                events.length() > 0 -> { events.remove(0); droppedEvents++; true }
                failures.length() > 0 -> { failures.remove(0); true }
                wifiTransitions.length() > 0 -> { wifiTransitions.remove(0); true }
                sessions.length() > 0 -> { sessions.remove(0); true }
                else -> false
            }
            if (!removed) break
        }
        if (droppedEvents > 0 || exportBytes().size > maxExportBytes) {
            root.getJSONObject("summary")
                .put("truncated", true)
                .put("uploadSizeLimited", true)
                .put("eventsDroppedForUpload", droppedEvents)
        }
        return root.toString()
    }

    fun currentNetworkDetails(): JSONObject {
        val active = runCatching { connectivity.activeNetwork }.getOrNull()
        val activeCaps = active?.let { runCatching { connectivity.getNetworkCapabilities(it) }.getOrNull() }
        val wifi = wifiNetwork
        val wifiCaps = wifi?.let { runCatching { connectivity.getNetworkCapabilities(it) }.getOrNull() }
        val wifiLinks = wifi?.let { runCatching { connectivity.getLinkProperties(it) }.getOrNull() }
        return JSONObject()
            .put("defaultNetworkPresent", active != null)
            .put("defaultNetwork", active?.toString() ?: JSONObject.NULL)
            .put("defaultNetworkHandle", active?.networkHandle ?: JSONObject.NULL)
            .put("defaultNetworkTransports", transportNames(activeCaps))
            .put("defaultInternet", activeCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: false)
            .put("defaultValidated", activeCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: false)
            .put("defaultMetered", activeCaps?.let { !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) } ?: JSONObject.NULL)
            .put("activeNetworkIsWifi", activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ?: false)
            .put("wifiNetworkPresent", wifi != null)
            .put("wifiNetwork", wifi?.toString() ?: JSONObject.NULL)
            .put("wifiNetworkHandle", wifi?.networkHandle ?: JSONObject.NULL)
            .put("wifiIsDefaultNetwork", wifi != null && wifi == active)
            .put("wifiCapabilities", wifiCaps?.let { capabilitiesDetails(it) } ?: JSONObject.NULL)
            .put("wifiLinkProperties", wifi?.let { network -> wifiLinks?.let { linkPropertiesDetails(network, it) } } ?: JSONObject.NULL)
            .put("wifiRadio", wifiRadioDetails())
            .put("power", powerDetails())
    }

    private fun capabilitiesDetails(caps: NetworkCapabilities): JSONObject = JSONObject()
        .put("wifi", caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
        .put("cellular", caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
        .put("ethernet", caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        .put("vpn", caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
        .put("internetCapability", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
        .put("validated", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        .put("notMetered", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        .put("metered", !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        .put("notRoaming", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING))
        .put("notSuspended", if (Build.VERSION.SDK_INT >= 28) caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED) else JSONObject.NULL)

    private fun transportNames(caps: NetworkCapabilities?): JSONArray {
        val result = JSONArray()
        if (caps == null) return result
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) result.put("WIFI")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) result.put("CELLULAR")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) result.put("ETHERNET")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) result.put("VPN")
        return result
    }

    private fun linkPropertiesDetails(network: Network, props: LinkProperties): JSONObject {
        val addresses = JSONArray()
        props.linkAddresses.forEach { addresses.put(it.address.hostAddress + "/" + it.prefixLength) }
        val routes = JSONArray()
        props.routes.forEach { route ->
            routes.put(JSONObject()
                .put("destination", route.destination.toString())
                .put("gateway", route.gateway?.hostAddress ?: JSONObject.NULL)
                .put("defaultRoute", route.isDefaultRoute)
                .put("routeDescription", route.toString()))
        }
        val dns = JSONArray()
        props.dnsServers.forEach { dns.put(it.hostAddress) }
        return JSONObject()
            .put("network", network.toString())
            .put("networkHandle", network.networkHandle)
            .put("interfaceName", props.interfaceName ?: JSONObject.NULL)
            .put("linkAddresses", addresses)
            .put("routes", routes)
            .put("dnsServers", dns)
            .put("domains", props.domains ?: JSONObject.NULL)
            .put("mtu", props.mtu)
            .put("httpProxyPresent", props.httpProxy != null)
    }

    @Suppress("DEPRECATION")
    private fun wifiRadioDetails(): JSONObject {
        val info = runCatching { wifiManager?.connectionInfo }.getOrNull()
        return JSONObject()
            .put("wifiEnabled", runCatching { wifiManager?.isWifiEnabled }.getOrNull() ?: false)
            .put("rssiDbm", info?.rssi ?: JSONObject.NULL)
            .put("linkSpeedMbps", info?.linkSpeed ?: JSONObject.NULL)
            .put("frequencyMHz", info?.frequency ?: JSONObject.NULL)
            .put("supplicantState", info?.supplicantState?.name ?: JSONObject.NULL)
            .put("txLinkSpeedMbps", if (Build.VERSION.SDK_INT >= 29) info?.txLinkSpeedMbps ?: JSONObject.NULL else JSONObject.NULL)
            .put("rxLinkSpeedMbps", if (Build.VERSION.SDK_INT >= 29) info?.rxLinkSpeedMbps ?: JSONObject.NULL else JSONObject.NULL)
            .put("wifiStandard", if (Build.VERSION.SDK_INT >= 30) info?.wifiStandard ?: JSONObject.NULL else JSONObject.NULL)
    }

    private fun powerDetails(): JSONObject = JSONObject()
        .put("powerSaveMode", runCatching { power.isPowerSaveMode }.getOrDefault(false))
        .put("deviceIdleMode", runCatching { power.isDeviceIdleMode }.getOrDefault(false))
        .put("interactive", runCatching { power.isInteractive }.getOrDefault(true))

    private fun sanitizeObject(source: JSONObject): JSONObject {
        val clean = JSONObject()
        val keys = source.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val normalized = key.lowercase()
            val value = source.opt(key)
            val safeValue = when {
                normalized in setOf("token", "access_token", "refresh_token", "authorization", "bearer", "password", "tokenvalue", "cookie", "set-cookie", "ssid", "bssid") ->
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
        var safe = value
        val patterns = listOf(
            Regex("""(?i)(token=)[^&\s"']+"""),
            Regex("""(?i)(authorization\s*[:=]\s*)(bearer\s+)?[^\s,;]+"""),
            Regex("""(?i)(cookie\s*[:=]\s*)[^\r\n]+""")
        )
        patterns.forEach { regex ->
            safe = safe.replace(regex) { match -> match.groupValues[1] + "<redacted>" }
        }
        return safe
    }

    companion object {
        private const val KEY_EVENTS = "events"
        private const val KEY_TOTAL_EVENTS = "total_events"

        fun exceptionDetails(error: Throwable): JSONObject {
            val causes = JSONArray()
            var current: Throwable? = error
            var depth = 0
            while (current != null && depth < 6) {
                val stack = JSONArray()
                current.stackTrace.take(8).forEach { frame ->
                    stack.put("${frame.className}.${frame.methodName}(${frame.fileName ?: "?"}:${frame.lineNumber})")
                }
                causes.put(JSONObject()
                    .put("class", current.javaClass.name)
                    .put("message", current.message ?: "")
                    .put("stackTop", stack))
                current = current.cause
                depth++
            }
            return JSONObject()
                .put("exceptionClass", error.javaClass.name)
                .put("exceptionMessage", error.message ?: "")
                .put("causeChain", causes)
        }
    }
}
