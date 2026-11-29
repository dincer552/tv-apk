package com.dincer552.tvremote

import android.content.Context
import android.net.Network
import android.net.wifi.WifiManager
import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

sealed class SamsungWifiState {
    data object Disconnected : SamsungWifiState()
    data object Connecting : SamsungWifiState()
    data object WaitingForApproval : SamsungWifiState()
    data object Connected : SamsungWifiState()
    data class Reconnecting(val attempt: Int, val delaySeconds: Int, val reason: String) : SamsungWifiState()
    data class Failed(val reason: String) : SamsungWifiState()
}

/**
 * Samsung Tizen local-network remote protocol.
 *
 * The same TV device name and persisted token are reused for reconnects. A transport
 * failure or slow handshake must never erase a previously granted token. Only an
 * explicit TV authorization rejection blocks automatic reconnect; the user can
 * deliberately reset pairing from the Wi-Fi screen if the TV's trusted-device
 * entry was removed.
 */
class SamsungWifiClient(
    private val diagnostics: WifiDiagnostics,
    private val isTokenRejected: () -> Boolean,
    private val onTokenRejected: (Boolean) -> Unit,
    private val onState: (SamsungWifiState) -> Unit,
    private val onToken: (String) -> Unit,
    private val onTvInfo: (String?) -> Unit
) {
    private val trustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
    private val sslSocketFactory = SSLContext.getInstance("TLS")
        .apply { init(null, arrayOf(trustManager), SecureRandom()) }.socketFactory
    // Per-attempt clients share dispatchers/pools but bind to the exact Android Wi-Fi Network.
    private val remoteHttpBase = OkHttpClient.Builder()
        .sslSocketFactory(sslSocketFactory, trustManager)
        .hostnameVerifier { _, _ -> true }
        .connectTimeout(5, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val infoHttpBase = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .callTimeout(3, TimeUnit.SECONDS)
        .build()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val sessionId = AtomicLong(0)
    @Volatile private var socket: WebSocket? = null
    @Volatile private var host: String? = null
    @Volatile private var token: String? = null
    @Volatile private var approved = false
    @Volatile private var rejectedToken: String? = null
    @Volatile private var retryCount = 0
    @Volatile private var retryTask: ScheduledFuture<*>? = null
    @Volatile private var handshakeTask: ScheduledFuture<*>? = null
    @Volatile private var closed = false
    @Volatile private var connectedAtMs = 0L
    @Volatile private var socketOpenedAtMs = 0L
    @Volatile private var reconnectPending = false
    private val attemptCounter = AtomicLong(0)

    fun connect(ip: String, savedToken: String?) {
        val cleanIp = ip.trim()
        val octets = cleanIp.split('.')
        val validIp = octets.size == 4 && octets.all { part ->
            part.toIntOrNull()?.let { it in 0..255 } == true
        }
        if (!validIp) {
            log("connect_rejected_invalid_host", "ERROR", "Geçersiz TV IPv4 adresi.", details = JSONObject().put("input", cleanIp))
            onState(SamsungWifiState.Failed("Geçerli bir TV IPv4 adresi gir."))
            return
        }

        val cleanToken = savedToken?.takeIf { it.isNotBlank() }
        if (cleanToken != null && (rejectedToken == cleanToken || isTokenRejected())) {
            log("connect_blocked_rejected_token", "ERROR",
                "TV bu kayıtlı token'ı daha önce açıkça reddetti; aynı token ile tekrar tekrar bağlantı denenmedi.",
                host = cleanIp, tokenPresent = true)
            onState(SamsungWifiState.Failed(
                "TV kayıtlı eşleşmeyi açıkça reddetti. Token korundu ve otomatik tekrar durduruldu. TV'de SmartThings/Harici Cihaz Yönetimi listesinden TV Kumanda kaydını kontrol et; gerekirse Eşleşmeyi sıfırla düğmesini kullan."
            ))
            return
        }

        closed = false
        val generation = sessionId.incrementAndGet()
        cancelPendingTasks()
        socket?.cancel()
        socket = null
        host = cleanIp
        token = cleanToken
        approved = cleanToken != null
        retryCount = 0
        reconnectPending = false
        connectedAtMs = 0L
        socketOpenedAtMs = 0L

        log(
            "connect_requested",
            "INFO",
            if (approved) "TV bağlantısı saklanan eşleşme token'ı ile başlatıldı." else "TV bağlantısı ilk eşleştirme için token olmadan başlatıldı.",
            host = cleanIp,
            session = generation,
            tokenPresent = approved,
            details = networkDetails()
        )
        publishState(SamsungWifiState.Connecting)
        attemptConnect(generation)
    }

    private fun attemptConnect(generation: Long) {
        if (!isCurrent(generation)) return
        scheduler.execute {
            if (!isCurrent(generation)) return@execute
            val currentHost = host ?: return@execute
            val wifiNetwork = diagnostics.currentWifiNetwork()
            if (wifiNetwork == null) {
                log("connect_waiting_for_wifi", "WARN",
                    "Yerel Wi-Fi ağı henüz hazır değil; TV bağlantısı mobil veri üzerinden denenmedi.",
                    host = currentHost, session = generation, attempt = retryCount + 1,
                    tokenPresent = !token.isNullOrBlank(), details = networkDetails())
                if (approved) scheduleReconnect(generation, "TV'nin bulunduğu Wi-Fi ağı henüz kullanılamıyor.")
                else publishState(SamsungWifiState.Failed("Telefonun Wi-Fi bağlantısı hazır değil. Aynı yerel ağa bağlanıp tekrar dene."))
                return@execute
            }
            val attemptId = attemptCounter.incrementAndGet()
            connectedAtMs = 0L
            socketOpenedAtMs = 0L
            val remoteHttp = remoteHttpBase.newBuilder().socketFactory(wifiNetwork.socketFactory).build()
            val infoHttp = infoHttpBase.newBuilder().socketFactory(wifiNetwork.socketFactory).build()
            log(
                "attempt_started",
                "INFO",
                "WebSocket bağlantı denemesi başladı; soket doğrudan Wi-Fi ağına bağlandı.",
                host = currentHost,
                session = generation,
                attempt = retryCount + 1,
                tokenPresent = !token.isNullOrBlank(),
                details = JSONObject()
                    .put("attemptId", attemptId)
                    .put("webSocketPort", 8002)
                    .put("infoPort", 8001)
                    .put("tls", true)
                    .put("networkBound", true)
                    .put("wifiNetwork", wifiNetwork.toString())
                    .put("wifiNetworkHandle", wifiNetwork.networkHandle)
                    .put("network", networkDetails())
            )

            // TV metadata is diagnostic only. Port 8001 failing must not prevent the
            // actual remote-control WebSocket on port 8002 from being attempted.
            val info = fetchTvInfo(currentHost, generation, attemptId, infoHttp)
            if (!isCurrent(generation)) return@execute
            onTvInfo(info)

            val displayName = Base64.getEncoder().encodeToString("TV Kumanda".toByteArray(Charsets.UTF_8))
            val url = "wss://$currentHost:8002/api/v2/channels/samsung.remote.control?name=" +
                URLEncoder.encode(displayName, "UTF-8") +
                (token?.let { "&token=" + URLEncoder.encode(it, "UTF-8") } ?: "")
            // Never write the URL to diagnostics: the query string contains the pairing token.
            val request = Request.Builder().url(url).build()
            try {
                socket = remoteHttp.newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (!isCurrent(generation)) {
                            webSocket.close(1000, "stale session")
                            return
                        }
                        socketOpenedAtMs = SystemClock.elapsedRealtime()
                        log(
                            "websocket_open",
                            "INFO",
                            "TLS WebSocket açıldı; Samsung kanal onayı bekleniyor.",
                            host = currentHost,
                            session = generation,
                            attempt = retryCount + 1,
                            tokenPresent = !token.isNullOrBlank(),
                            details = JSONObject()
                                .put("attemptId", attemptId)
                                .put("httpCode", response.code)
                                .put("protocol", response.protocol.toString())
                                .put("tokenSent", approved)
                                .put("tlsVersion", response.handshake?.tlsVersion?.javaName ?: JSONObject.NULL)
                                .put("cipherSuite", response.handshake?.cipherSuite?.javaName ?: JSONObject.NULL)
                                .put("networkBound", true)
                                .put("wifiNetwork", wifiNetwork.toString())
                        )
                        if (approved) {
                            publishState(SamsungWifiState.Connecting)
                            handshakeTask?.cancel(false)
                            handshakeTask = scheduler.schedule({
                                if (isCurrent(generation) && approved) {
                                    log(
                                        "token_handshake_timeout",
                                        "WARN",
                                        "Kayıtlı token ile WebSocket açıldı ancak ms.channel.connect olayı 25 saniyede gelmedi. Token silinmedi; aynı eşleşmeyle yeniden denenecek.",
                                        host = currentHost,
                                        session = generation,
                                        attempt = retryCount + 1,
                                        tokenPresent = true,
                                        details = networkDetails()
                                    )
                                    // Do not clear token here. A delayed TV response or
                                    // temporary network stall is not proof of revocation.
                                    webSocket.close(4000, "Samsung channel handshake timeout")
                                    scheduleReconnect(generation, "Samsung kanal onayı 25 saniyede gelmedi.")
                                }
                            }, 25, TimeUnit.SECONDS)
                        } else {
                            publishState(SamsungWifiState.WaitingForApproval)
                            log(
                                "waiting_for_tv_approval",
                                "INFO",
                                "İlk eşleştirme isteği TV'ye ulaştı; TV ekranında izin bekleniyor.",
                                host = currentHost,
                                session = generation,
                                tokenPresent = false
                            )
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (!isCurrent(generation)) return
                        val json = runCatching { JSONObject(text) }.getOrNull()
                        if (json == null) {
                            log("invalid_tv_message", "WARN", "TV'den JSON olmayan veya okunamayan mesaj geldi.",
                                host = currentHost, session = generation,
                                details = JSONObject().put("messageLength", text.length))
                            return
                        }
                        val event = json.optString("event").ifBlank { "no_event" }
                        when (event) {
                            "ms.channel.connect" -> {
                                handshakeTask?.cancel(false)
                                retryTask?.cancel(false)
                                retryTask = null
                                reconnectPending = false
                                retryCount = 0
                                val newToken = json.optJSONObject("data")?.optString("token").orEmpty()
                                val previousToken = token
                                val tokenRotated = newToken.isNotBlank() && newToken != previousToken
                                if (newToken.isNotBlank()) {
                                    token = newToken
                                    approved = true
                                    rejectedToken = null
                                    onTokenRejected(false)
                                    // The callback persists the new TV-issued token before UI reports Connected.
                                    onToken(newToken)
                                } else if (previousToken != null) {
                                    approved = true
                                    rejectedToken = null
                                    onTokenRejected(false)
                                    rejectedToken = null
                                } else {
                                    // Some TV firmware omits token in this event. Keep the
                                    // live connection, but it cannot be restored after app exit.
                                    approved = true
                                }
                                connectedAtMs = SystemClock.elapsedRealtime()
                                val handshakeDuration = if (socketOpenedAtMs > 0L) connectedAtMs - socketOpenedAtMs else -1L
                                log(
                                    "channel_connected",
                                    "INFO",
                                    if (newToken.isNotBlank()) "Samsung kanalı bağlandı; TV'nin verdiği token alındı." else "Samsung kanalı bağlandı; TV bu yanıtta yeni token göndermedi.",
                                    host = currentHost,
                                    session = generation,
                                    tokenPresent = !token.isNullOrBlank(),
                                    details = JSONObject()
                                        .put("tokenReceived", newToken.isNotBlank())
                                        .put("tokenRotated", tokenRotated)
                                        .put("previousTokenPresent", previousToken != null)
                                        .put("attemptId", attemptId)
                                        .put("webSocketToChannelMs", handshakeDuration)
                                        .put("clientName", "TV Kumanda")
                                        .put("network", networkDetails())
                                )
                                publishState(SamsungWifiState.Connected)
                            }
                            "ms.channel.unauthorized" -> {
                                rejectSavedToken(generation, "TV ms.channel.unauthorized olayı gönderdi.", event)
                            }
                            "ms.channel.timeOut" -> {
                                log("tv_channel_timeout", "WARN", "TV ms.channel.timeOut olayı gönderdi.",
                                    host = currentHost, session = generation, attempt = retryCount + 1,
                                    tokenPresent = !token.isNullOrBlank(),
                                    details = JSONObject()
                                        .put("attemptId", attemptId)
                                        .put("messageTopLevelKeys", json.keys().asSequence().toList())
                                        .put("dataKeys", jsonKeys(json.optJSONObject("data")) )
                                        .put("network", networkDetails()))
                                if (approved) {
                                    scheduleReconnect(generation, "TV kanal zaman aşımı bildirdi.")
                                    webSocket.close(4001, "Samsung channel timeout")
                                } else {
                                    invalidateSession(generation)
                                    publishState(SamsungWifiState.Failed("TV eşleştirme isteğinin süresi doldu. Yeniden bağlanıp TV'de İzin Ver seç."))
                                }
                            }
                            "ms.error" -> {
                                val error = json.optJSONObject("error")
                                val errorCode = error?.optInt("code") ?: 0
                                val errorMessage = error?.optString("message").orEmpty()
                                val normalizedError = errorMessage.lowercase()
                                val authorizationError = errorCode == 401 || errorCode == 403 ||
                                    normalizedError.contains("unauthorized") ||
                                    normalizedError.contains("no authorized") ||
                                    normalizedError.contains("not authorized")
                                if (authorizationError) {
                                    rejectSavedToken(
                                        generation,
                                        "TV ms.error ile yetkilendirme reddi bildirdi: ${errorMessage.take(120)}",
                                        "ms_error_${errorCode}"
                                    )
                                } else {
                                    log("tv_ms_error", "WARN", "TV ms.error olayı gönderdi.",
                                        host = currentHost, session = generation, tokenPresent = !token.isNullOrBlank(),
                                        details = JSONObject()
                                            .put("errorCode", if (error != null) errorCode else JSONObject.NULL)
                                            .put("errorMessage", errorMessage.take(180))
                                    )
                                }
                            }
                            else -> {
                                // Preserve lifecycle visibility without storing raw TV payloads.
                                if (event.startsWith("ms.channel.")) {
                                    log("tv_channel_event", "DEBUG", "TV kanal yaşam döngüsü olayı alındı.",
                                        host = currentHost, session = generation, tokenPresent = !token.isNullOrBlank(),
                                        details = JSONObject().put("tvEvent", event))
                                }
                            }
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (!isCurrent(generation)) return
                        socket = null
                        handshakeTask?.cancel(false)
                        val httpCode = response?.code
                        log(
                            "websocket_failure",
                            if (httpCode == 401 || httpCode == 403) "ERROR" else "WARN",
                            "WebSocket bağlantısı başarısız oldu.",
                            host = currentHost,
                            session = generation,
                            attempt = retryCount + 1,
                            tokenPresent = !token.isNullOrBlank(),
                            details = WifiDiagnostics.exceptionDetails(t)
                                .put("attemptId", attemptId)
                                .put("httpCode", httpCode ?: JSONObject.NULL)
                                .put("responseProtocol", response?.protocol?.toString() ?: JSONObject.NULL)
                                .put("responseMessage", response?.message ?: JSONObject.NULL)
                                .put("responseHeaders", JSONObject().apply {
                                    listOf("server", "date", "content-type", "connection", "upgrade").forEach { header ->
                                        response?.header(header)?.let { put(header, it.take(160)) }
                                    }
                                })
                                .put("peerReservedCloseCode1005", t.message.orEmpty().contains("1005"))
                                .put("networkBound", true)
                                .put("wifiNetwork", wifiNetwork.toString())
                                .put("network", networkDetails())
                                .put("tokenWasSent", approved)
                        )
                        if (httpCode == 401 || httpCode == 403) {
                            rejectSavedToken(generation, "TV WebSocket HTTP $httpCode ile erişimi reddetti.", "http_$httpCode")
                        } else {
                            scheduleReconnect(generation, t.message ?: "Wi-Fi bağlantısı kesildi.")
                        }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        if (!isCurrent(generation)) return
                        socket = null
                        handshakeTask?.cancel(false)
                        val duration = if (connectedAtMs > 0L) (SystemClock.elapsedRealtime() - connectedAtMs) else 0L
                        log(
                            "websocket_closed",
                            if (code == 1000) "INFO" else "WARN",
                            "WebSocket kapandı.",
                            host = currentHost,
                            session = generation,
                            attempt = retryCount,
                            tokenPresent = !token.isNullOrBlank(),
                            details = JSONObject()
                                .put("closeCode", code)
                                .put("closeReason", reason.take(180))
                                .put("connectedDurationMs", duration)
                                .put("webSocketOpenDurationMs", if (socketOpenedAtMs > 0L) SystemClock.elapsedRealtime() - socketOpenedAtMs else JSONObject.NULL)
                                .put("attemptId", attemptId)
                                .put("wasAuthorized", approved)
                        )
                        if (approved) {
                            scheduleReconnect(generation, "TV bağlantıyı kapattı ($code).")
                        } else {
                            publishState(SamsungWifiState.Failed("İlk eşleştirme tamamlanmadan TV bağlantıyı kapattı. Yeniden bağlanıp TV'de İzin Ver seç."))
                        }
                    }
                })
            } catch (error: Exception) {
                log("websocket_create_exception", "ERROR", "WebSocket istemcisi oluşturulamadı.",
                    host = currentHost, session = generation, tokenPresent = !token.isNullOrBlank(),
                    details = WifiDiagnostics.exceptionDetails(error).put("network", networkDetails()))
                scheduleReconnect(generation, error.message ?: "WebSocket başlatılamadı.")
            }
        }
    }

    private fun rejectSavedToken(generation: Long, reason: String, source: String) {
        if (!isCurrent(generation)) return
        val rejected = token
        if (!rejected.isNullOrBlank()) rejectedToken = rejected
        if (!rejected.isNullOrBlank()) onTokenRejected(true)
        approved = false
        log(
            "authorization_rejected",
            "ERROR",
            reason + " Kayıtlı token silinmedi; otomatik tekrar durduruldu.",
            host = host,
            session = generation,
            tokenPresent = !rejected.isNullOrBlank(),
            details = JSONObject().put("source", source).put("tokenPreserved", !rejected.isNullOrBlank())
        )
        invalidateSession(generation)
        publishState(SamsungWifiState.Failed(
            if (rejected.isNullOrBlank()) "TV bağlantı iznini reddetti. TV'de bu uygulama için izin verildiğini kontrol et."
            else "TV kayıtlı eşleşmeyi reddetti. Token silinmedi ve tekrar tekrar izin penceresi açılmaması için denemeler durduruldu. TV'deki güvenilir cihaz kaydını kontrol et; gerekirse Wi-Fi ekranından Eşleşmeyi sıfırla."
        ))
    }

    @Synchronized
    private fun scheduleReconnect(generation: Long, reason: String) {
        if (!isCurrent(generation) || !approved) {
            if (isCurrent(generation)) {
                log("reconnect_not_scheduled", "ERROR", "Yeniden bağlanma başlatılmadı; geçerli yetkili token yok.",
                    host = host, session = generation, tokenPresent = !token.isNullOrBlank(),
                    details = JSONObject().put("reason", reason))
                publishState(SamsungWifiState.Failed(reason))
            }
            return
        }
        if (reconnectPending) {
            log("reconnect_duplicate_suppressed", "DEBUG",
                "Aynı bağlantı hatası için ikinci bir yeniden deneme isteği engellendi.",
                host = host, session = generation, attempt = retryCount,
                tokenPresent = !token.isNullOrBlank(),
                details = JSONObject().put("reason", reason))
            return
        }
        reconnectPending = true
        retryCount += 1
        val scheduledAttempt = retryCount
        val delay = when (retryCount) {
            1 -> 2
            2 -> 4
            3 -> 8
            4 -> 15
            else -> 30
        }
        log(
            "reconnect_scheduled",
            "WARN",
            "Aynı TV token'ı korunarak yeniden bağlantı planlandı.",
            host = host,
            session = generation,
            attempt = scheduledAttempt,
            tokenPresent = true,
            details = JSONObject().put("delaySeconds", delay).put("reason", reason)
                .put("scheduledAtElapsedMs", SystemClock.elapsedRealtime())
                .put("wifiAvailable", diagnostics.currentWifiNetwork() != null)
                .put("network", networkDetails())
        )
        publishState(SamsungWifiState.Reconnecting(retryCount, delay, reason))
        retryTask?.cancel(false)
        retryTask = scheduler.schedule({
            reconnectPending = false
            retryTask = null
            if (isCurrent(generation) && approved) {
                log("reconnect_attempt", "INFO", "Otomatik yeniden bağlantı denemesi başladı.",
                    host = host, session = generation, attempt = scheduledAttempt, tokenPresent = true,
                    details = JSONObject().put("actualStartElapsedMs", SystemClock.elapsedRealtime())
                        .put("delaySeconds", delay).put("wifiAvailable", diagnostics.currentWifiNetwork() != null))
                attemptConnect(generation)
            }
        }, delay.toLong(), TimeUnit.SECONDS)
    }

    private fun invalidateSession(generation: Long) {
        if (sessionId.compareAndSet(generation, generation + 1)) {
            cancelPendingTasks()
            socket?.cancel()
            socket = null
        }
    }

    fun sendKey(code: String): Boolean {
        val ws = socket
        if (ws == null || !approved) {
            log("key_send_blocked", "WARN", "Tuş komutu gönderilemedi; WebSocket bağlı veya yetkili değil.",
                host = host, session = sessionId.get(), tokenPresent = !token.isNullOrBlank(),
                details = JSONObject().put("keyCodeLength", code.length).put("socketPresent", ws != null).put("authorized", approved))
            return false
        }
        val params = JSONObject()
            .put("Cmd", "Click")
            .put("DataOfCmd", code)
            .put("Option", "false")
            .put("TypeOfRemote", "SendRemoteKey")
        val payload = JSONObject().put("method", "ms.remote.control").put("params", params).toString()
        val sent = ws.send(payload)
        if (!sent) {
            log("key_send_failed", "WARN", "OkHttp WebSocket send() false döndürdü.",
                host = host, session = sessionId.get(), tokenPresent = !token.isNullOrBlank(),
                details = JSONObject().put("keyCodeLength", code.length))
            scheduleReconnect(sessionId.get(), "Komut gönderilemedi; WebSocket hazır değil.")
        }
        return sent
    }

    fun disconnect(resetState: Boolean = true) {
        val generation = sessionId.incrementAndGet()
        cancelPendingTasks()
        val hadSocket = socket != null
        log("manual_disconnect", "INFO", "Uygulama bağlantıyı kapattı.",
            host = host, session = generation, tokenPresent = !token.isNullOrBlank(),
            details = JSONObject().put("socketWasPresent", hadSocket))
        socket?.close(1000, "user disconnect")
        socket = null
        approved = false
        connectedAtMs = 0L
        if (resetState) publishState(SamsungWifiState.Disconnected)
    }

    fun close() {
        closed = true
        val generation = sessionId.incrementAndGet()
        cancelPendingTasks()
        log(
            "client_destroyed",
            "INFO",
            "Android Activity istemcisi kapatıldı; uygulama yaşam döngüsü nedeniyle WebSocket sonlandırılıyor.",
            host = host,
            session = generation,
            tokenPresent = !token.isNullOrBlank(),
            details = JSONObject().put("socketWasPresent", socket != null)
        )
        socket?.close(1000, "activity destroyed")
        socket = null
        approved = false
        scheduler.shutdownNow()
        remoteHttpBase.dispatcher.executorService.shutdown()
        remoteHttpBase.connectionPool.evictAll()
        infoHttpBase.dispatcher.executorService.shutdown()
        infoHttpBase.connectionPool.evictAll()
    }

    private fun cancelPendingTasks() {
        retryTask?.cancel(false)
        retryTask = null
        reconnectPending = false
        handshakeTask?.cancel(false)
        handshakeTask = null
    }

    private fun isCurrent(generation: Long): Boolean = !closed && sessionId.get() == generation

    private fun fetchTvInfo(ip: String, generation: Long, attemptId: Long, client: OkHttpClient): String? {
        val started = SystemClock.elapsedRealtime()
        log("tv_info_probe_started", "DEBUG", "TV bilgi uç noktası (TCP 8001) kontrol ediliyor.",
            host = ip, session = generation, attempt = retryCount + 1,
            details = JSONObject().put("attemptId", attemptId).put("timeoutMs", 3000)
                .put("networkBound", true).put("network", networkDetails()))
        return try {
            client.newCall(Request.Builder().url("http://$ip:8001/api/v2/").build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                log(
                    "tv_info_probe_result",
                    if (response.isSuccessful) "INFO" else "WARN",
                    "TV bilgi uç noktası yanıt verdi.",
                    host = ip,
                    session = generation,
                    details = JSONObject().put("attemptId", attemptId)
                        .put("httpCode", response.code).put("bodyLength", body.length)
                        .put("latencyMs", SystemClock.elapsedRealtime() - started)
                        .put("contentType", response.header("content-type") ?: JSONObject.NULL)
                        .put("networkBound", true)
                )
                if (!response.isSuccessful) null else {
                    val json = JSONObject(body)
                    val device = json.optJSONObject("device") ?: return@use null
                    val name = device.optString("name", "Samsung TV")
                    val model = device.optString("modelName", "")
                    val mac = device.optString("wifiMac", "")
                    "${name} · ${model}" + if (mac.isNotBlank()) " · MAC $mac" else ""
                }
            }
        } catch (error: Exception) {
            log("tv_info_probe_failed", "WARN",
                "TV bilgi uç noktası alınamadı; bu durum WebSocket kumanda bağlantısını engellemez.",
                host = ip, session = generation,
                details = WifiDiagnostics.exceptionDetails(error)
                    .put("attemptId", attemptId)
                    .put("latencyMs", SystemClock.elapsedRealtime() - started)
                    .put("network", networkDetails()))
            null
        }
    }

    private fun jsonKeys(value: JSONObject?): JSONArray {
        val result = org.json.JSONArray()
        if (value != null) {
            val iterator = value.keys()
            while (iterator.hasNext()) result.put(iterator.next())
        }
        return result
    }

    private fun networkDetails(): JSONObject = diagnostics.currentNetworkDetails()

    private fun log(
        event: String,
        level: String,
        message: String,
        host: String? = this.host,
        session: Long? = null,
        attempt: Int? = null,
        tokenPresent: Boolean? = null,
        details: JSONObject? = null
    ) {
        diagnostics.record(
            event = event,
            level = level,
            message = message,
            host = host,
            sessionId = session,
            attempt = attempt,
            tokenPresent = tokenPresent,
            details = details
        )
    }

    private fun publishState(state: SamsungWifiState) {
        onState(state)
    }

    fun wakeTv(mac: String, ip: String?) {
        Thread {
            runCatching {
                val parts = mac.trim().split(':', '-')
                require(parts.size == 6)
                val address = ByteArray(6) { i -> parts[i].toInt(16).toByte() }
                val packet = ByteArray(102) { i ->
                    if (i < 6) 0xFF.toByte() else address[(i - 6) % 6]
                }
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    val targets = mutableListOf("255.255.255.255")
                    val octets = ip?.split('.')
                    if (octets?.size == 4) targets += "${octets[0]}.${octets[1]}.${octets[2]}.255"
                    repeat(3) {
                        targets.forEach { target ->
                            listOf(9, 7).forEach { port ->
                                runCatching {
                                    val addr = InetAddress.getByName(target)
                                    socket.send(DatagramPacket(packet, packet.size, addr, port))
                                }
                            }
                        }
                        Thread.sleep(100)
                    }
                }
            }
        }.start()
    }

    companion object {
        fun discover(context: Context, timeoutMs: Int = 2500): List<String> {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val multicastLock = wifi.createMulticastLock("tvremote-ssdp").apply {
                setReferenceCounted(false)
                acquire()
            }
            val targets = listOf(
                "urn:samsung.com:device:RemoteControlReceiver:1",
                "urn:dial-multiscreen-org:service:dial:1",
                "urn:schemas-upnp-org:device:MediaRenderer:1"
            )
            val found = linkedSetOf<String>()
            try {
                DatagramSocket().use { socket ->
                    socket.soTimeout = 300
                    val group = InetAddress.getByName("239.255.255.250")
                    targets.forEach { target ->
                        val message = listOf(
                            "M-SEARCH * HTTP/1.1",
                            "HOST: 239.255.255.250:1900",
                            "MAN: \"ssdp:discover\"",
                            "MX: 2",
                            "ST: $target",
                            "", ""
                        ).joinToString("\r\n").toByteArray()
                        socket.send(DatagramPacket(message, message.size, group, 1900))
                    }
                    val deadline = System.currentTimeMillis() + timeoutMs
                    val buffer = ByteArray(2048)
                    while (System.currentTimeMillis() < deadline) {
                        val packet = DatagramPacket(buffer, buffer.size)
                        try {
                            socket.receive(packet)
                            packet.address.hostAddress?.let { found += it }
                        } catch (_: SocketTimeoutException) { }
                    }
                }
                return found.toList()
            } finally {
                if (multicastLock.isHeld) multicastLock.release()
            }
        }
    }
}
