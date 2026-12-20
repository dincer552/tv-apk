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
import java.util.ArrayDeque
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
    private val onTvInfo: (String?) -> Unit,
    private val onKeyboardState: (Boolean) -> Unit,
    private val onImeSupported: (Boolean?) -> Unit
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
        .pingInterval(30, TimeUnit.SECONDS)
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
    @Volatile private var pairingRetryCount = 0
    @Volatile private var initialPairingRetryCount = 0
    @Volatile private var retryTask: ScheduledFuture<*>? = null
    @Volatile private var wifiRestoreTask: ScheduledFuture<*>? = null
    @Volatile private var handshakeTask: ScheduledFuture<*>? = null
    @Volatile private var closed = false
    @Volatile private var connectedAtMs = 0L
    @Volatile private var socketOpenedAtMs = 0L
    @Volatile private var reconnectPending = false
    private val attemptCounter = AtomicLong(0)
    @Volatile private var activeAttemptId = 0L
    @Volatile private var channelConnected = false
    @Volatile private var connectionInFlight = false
    @Volatile private var awaitingApproval = false
    @Volatile private var pairingTimeoutTask: ScheduledFuture<*>? = null
    @Volatile private var imeSupported: Boolean? = null
    @Volatile private var imeActive = false
    private data class PendingKey(val code: String, val queuedAtMs: Long)
    private val pendingKeyLock = Any()
    private val pendingKeys = ArrayDeque<PendingKey>()
    private val maxPendingKeys = 8
    private val pendingKeyTtlMs = 8_000L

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

        val previousHost = host
        closed = false
        val generation = sessionId.incrementAndGet()
        cancelPendingTasks()
        socket?.cancel()
        socket = null
        host = cleanIp
        token = cleanToken
        approved = cleanToken != null
        channelConnected = false
        connectionInFlight = true
        awaitingApproval = false
        pairingTimeoutTask?.cancel(false)
        pairingTimeoutTask = null
        if (previousHost != null && previousHost != cleanIp) synchronized(pendingKeyLock) { pendingKeys.clear() }
        retryCount = 0
        pairingRetryCount = 0
        initialPairingRetryCount = 0
        reconnectPending = false
        connectedAtMs = 0L
        socketOpenedAtMs = 0L
        imeSupported = null
        onImeSupported(null)
        publishImeActive(false, "connection_reset", generation)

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
                connectionInFlight = false
                log("connect_waiting_for_wifi", "WARN",
                    "Yerel Wi-Fi ağı henüz hazır değil; TV bağlantısı mobil veri üzerinden denenmedi.",
                    host = currentHost, session = generation, attempt = retryCount + 1,
                    tokenPresent = !token.isNullOrBlank(), details = networkDetails())
                if (approved) scheduleReconnect(generation, "TV'nin bulunduğu Wi-Fi ağı henüz kullanılamıyor.")
                else publishState(SamsungWifiState.Failed("Telefonun Wi-Fi bağlantısı hazır değil. Aynı yerel ağa bağlanıp tekrar dene."))
                return@execute
            }
            val attemptId = attemptCounter.incrementAndGet()
            val attemptToken = token?.takeIf { it.isNotBlank() }
            val attemptTokenWasSent = attemptToken != null
            activeAttemptId = attemptId
            connectionInFlight = true
            channelConnected = false
            awaitingApproval = false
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

            // Port 8001 is metadata-only. It must never block the control socket.
            // Re-probing it on every failed retry caused many redundant 2-second
            // timeouts in the last diagnostics, so inspect on the first attempt and
            // every fifth retry only.
            if (attemptId == 1L || attemptId % 5L == 0L) {
                Thread({
                    if (isCurrentAttempt(generation, attemptId)) {
                        val info = fetchTvInfo(currentHost, generation, attemptId, infoHttp)
                        if (isCurrentAttempt(generation, attemptId)) onTvInfo(info)
                    }
                }, "tv-info-probe-$attemptId").start()
            }

            val displayName = Base64.getEncoder().encodeToString("TV Kumanda".toByteArray(Charsets.UTF_8))
            val url = "wss://$currentHost:8002/api/v2/channels/samsung.remote.control?name=" +
                URLEncoder.encode(displayName, "UTF-8") +
                (attemptToken?.let { "&token=" + URLEncoder.encode(it, "UTF-8") } ?: "")
            // Never write the URL to diagnostics: the query string contains the pairing token.
            val request = Request.Builder().url(url).build()
            try {
                socket = remoteHttp.newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (!isCurrentAttempt(generation, attemptId)) {
                            webSocket.close(1000, "stale session")
                            return
                        }
                        socket = webSocket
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
                                .put("tokenSent", attemptTokenWasSent)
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
                            awaitingApproval = true
                            publishState(SamsungWifiState.WaitingForApproval)
                            schedulePairingTimeout(generation, attemptId, webSocket, "TV'de İzin Ver bekleniyor.")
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
                        if (!isCurrentAttempt(generation, attemptId)) return
                        val json = runCatching { JSONObject(text) }.getOrNull()
                        if (json == null) {
                            log("invalid_tv_message", "WARN", "TV'den JSON olmayan veya okunamayan mesaj geldi.",
                                host = currentHost, session = generation,
                                details = JSONObject().put("messageLength", text.length))
                            return
                        }
                        val event = json.optString("event").ifBlank { "no_event" }
                        when (event) {
                            "ms.channel.connect", "ms.channel.ready" -> {
                                handshakeTask?.cancel(false)
                                pairingTimeoutTask?.cancel(false)
                                pairingTimeoutTask = null
                                awaitingApproval = false
                                connectionInFlight = false
                                channelConnected = true
                                approved = true
                                retryTask?.cancel(false)
                                retryTask = null
                                reconnectPending = false
                                retryCount = 0
                                pairingRetryCount = 0
                                initialPairingRetryCount = 0
                                val newToken = json.optJSONObject("data")?.optString("token")
                                    ?.takeIf { it.isNotBlank() }
                                    ?: json.optString("token").takeIf { it.isNotBlank() }.orEmpty()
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
                                flushPendingKeys(webSocket, generation, attemptId)
                            }
                            "ms.channel.unauthorized" -> {
                                // Samsung sends this when the Allow/Deny prompt is shown.
                                // It is not proof that an existing token has been revoked.
                                handshakeTask?.cancel(false)
                                awaitingApproval = true
                                channelConnected = false
                                // Samsung uses this event to display/require user approval.
                                // It is not an explicit HTTP/ms.error token rejection.
                                // Keep automatic recovery enabled when a saved token exists.
                                approved = attemptTokenWasSent
                                publishState(SamsungWifiState.WaitingForApproval)
                                schedulePairingTimeout(generation, attemptId, webSocket, "Samsung TV eşleşme onayı bekleniyor.")
                                log("pairing_required", "INFO",
                                    "Samsung TV eşleştirme izni istedi; token korunuyor ve ret olarak işaretlenmiyor.",
                                    host = currentHost, session = generation,
                                    tokenPresent = !token.isNullOrBlank(),
                                    details = JSONObject().put("attemptId", attemptId).put("savedTokenWasSent", attemptTokenWasSent))
                            }
                            "ms.remote.imeStart", "ms.remote.imeUpdate" -> {
                                publishImeActive(true, event, generation, attemptId)
                            }
                            "ms.remote.imeDone", "ms.remote.imeEnd" -> {
                                publishImeActive(false, event, generation, attemptId)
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
                                    channelConnected = false
                                    connectionInFlight = false
                                    scheduleReconnect(generation, "TV kanal zaman aşımı bildirdi.")
                                    webSocket.close(4001, "Samsung channel timeout")
                                } else {
                                    invalidateSession(generation)
                                    publishState(SamsungWifiState.Failed("TV eşleştirme isteğinin süresi doldu. Yeniden bağlanıp TV'de İzin Ver seç."))
                                }
                            }
                            "ms.channel.disconnect" -> {
                                log(
                                    "tv_channel_disconnect",
                                    "WARN",
                                    "Samsung TV aktif kumanda kanalını sonlandırdı; kayıtlı eşleşme korunarak yeniden bağlanılacak.",
                                    host = currentHost,
                                    session = generation,
                                    attempt = retryCount + 1,
                                    tokenPresent = !token.isNullOrBlank(),
                                    details = JSONObject()
                                        .put("attemptId", attemptId)
                                        .put("network", networkDetails())
                                )
                                publishImeActive(false, event, generation, attemptId)
                                if (approved) {
                                    channelConnected = false
                                    connectionInFlight = false
                                    scheduleReconnect(generation, "Samsung TV kumanda kanalını kapattı.")
                                    webSocket.close(4003, "Samsung channel disconnect")
                                } else {
                                    invalidateSession(generation)
                                    publishState(SamsungWifiState.Failed(
                                        "Samsung TV bağlantıyı kapattı. Tekrar bağlanıp TV'de İzin Ver seç."
                                    ))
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
                        if (!isCurrentAttempt(generation, attemptId)) return
                        if (socket === webSocket) socket = null
                        val pairingWasPending = awaitingApproval
                        publishImeActive(false, "websocket_failure", generation, attemptId)
                        channelConnected = false
                        connectionInFlight = false
                        handshakeTask?.cancel(false)
                        pairingTimeoutTask?.cancel(false)
                        pairingTimeoutTask = null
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
                                .put("tokenWasSent", attemptTokenWasSent)
                        )
                        if (httpCode == 401 || httpCode == 403) {
                            rejectSavedToken(generation, "TV WebSocket HTTP $httpCode ile erişimi reddetti.", "http_$httpCode")
                        } else if (SamsungConnectionPolicy.shouldRetryPairingClose(attemptTokenWasSent, pairingWasPending)) {
                            // The TV displayed/required approval but closed the pending
                            // socket with a reserved/empty close frame (OkHttp reports 1005).
                            // Keep the saved token and retry with bounded backoff so an
                            // approval made on the TV can complete on the next handshake.
                            approved = true
                            awaitingApproval = false
                            schedulePairingReconnect(generation, "Samsung TV eşleştirme onayı beklenirken kanal kapandı.")
                        } else if (pairingWasPending) {
                            scheduleInitialPairingRetry(generation, "İlk eşleştirme sırasında TV izin kanalı kapandı.")
                        } else if (approved) {
                            scheduleReconnect(generation, t.message ?: "Wi-Fi bağlantısı kesildi.")
                        } else {
                            scheduleInitialPairingRetry(generation, t.message ?: "İlk Samsung TV bağlantısı tamamlanamadı.")
                        }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        if (!isCurrentAttempt(generation, attemptId)) return
                        if (socket === webSocket) socket = null
                        publishImeActive(false, "websocket_closed", generation, attemptId)
                        channelConnected = false
                        connectionInFlight = false
                        handshakeTask?.cancel(false)
                        pairingTimeoutTask?.cancel(false)
                        pairingTimeoutTask = null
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
                        if (awaitingApproval && !token.isNullOrBlank()) {
                            approved = true
                            awaitingApproval = false
                            schedulePairingReconnect(generation, "Samsung TV eşleştirme izni beklenirken bağlantıyı kapattı ($code).")
                        } else if (approved) {
                            scheduleReconnect(generation, "TV bağlantıyı kapattı ($code).")
                        } else if (awaitingApproval) {
                            scheduleInitialPairingRetry(generation, "İlk eşleştirme sırasında TV izin kanalını kapattı ($code).")
                        } else if (code == 4002) {
                            publishState(SamsungWifiState.Failed("TV ekranındaki İzin Ver onayı zaman aşımına uğradı. TV'de izin verip yeniden bağlan."))
                        } else {
                            scheduleInitialPairingRetry(generation, "İlk eşleştirme sırasında TV bağlantıyı kapattı ($code).")
                        }
                    }
                })
            } catch (error: Exception) {
                log("websocket_create_exception", "ERROR", "WebSocket istemcisi oluşturulamadı.",
                    host = currentHost, session = generation, tokenPresent = !token.isNullOrBlank(),
                    details = WifiDiagnostics.exceptionDetails(error).put("network", networkDetails()))
                if (approved) {
                    scheduleReconnect(generation, error.message ?: "WebSocket başlatılamadı.")
                } else {
                    // Henüz onaylı bir eşleşme yok: soket başlatılamadı ve otomatik
                    // yeniden bağlanma için token yok; kullanıcı tekrar bağlanmalı.
                    publishState(SamsungWifiState.Failed(
                        "Samsung TV WebSocket başlatılamadı. Lütfen tekrar bağlanın."
                    ))
                }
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
        connectionInFlight = false
        channelConnected = false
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
                connectionInFlight = true
                log("reconnect_attempt", "INFO", "Otomatik yeniden bağlantı denemesi başladı.",
                    host = host, session = generation, attempt = scheduledAttempt, tokenPresent = true,
                    details = JSONObject().put("actualStartElapsedMs", SystemClock.elapsedRealtime())
                        .put("delaySeconds", delay).put("wifiAvailable", diagnostics.currentWifiNetwork() != null))
                attemptConnect(generation)
            }
        }, delay.toLong(), TimeUnit.SECONDS)
    }

    @Synchronized
    private fun scheduleInitialPairingRetry(generation: Long, reason: String) {
        if (!isCurrent(generation) || approved || !token.isNullOrBlank()) return
        if (reconnectPending) return
        val attempt = initialPairingRetryCount + 1
        val delay = SamsungConnectionPolicy.initialPairingRetryDelaySeconds(attempt)
        if (delay == null) {
            reconnectPending = false
            connectionInFlight = false
            awaitingApproval = false
            log("initial_pairing_retries_exhausted", "ERROR",
                "İlk TV eşleştirmesi için sınırlı bağlantı denemeleri tamamlandı; token alınmadı. TV açık ve telefon aynı Wi-Fi ağındayken BAĞLAN düğmesine yeniden bas.",
                host = host, session = generation, attempt = initialPairingRetryCount, tokenPresent = false,
                details = JSONObject().put("maxAutomaticAttempts", SamsungConnectionPolicy.MAX_INITIAL_PAIRING_RETRIES)
                    .put("reason", reason).put("wifiAvailable", diagnostics.currentWifiNetwork() != null))
            publishState(SamsungWifiState.Failed(
                "Samsung TV ilk bağlantısı kurulamadı. TV açık ve telefon aynı Wi-Fi ağındayken yeniden BAĞLAN'a bas; TV ekranında İzin Ver seç."
            ))
            return
        }
        initialPairingRetryCount = attempt
        reconnectPending = true
        connectionInFlight = false
        channelConnected = false
        awaitingApproval = false
        log("initial_pairing_retry_scheduled", "WARN",
            "İlk eşleştirme token olmadan güvenli şekilde yeniden deneniyor; TV izni atlanmıyor.",
            host = host, session = generation, attempt = attempt, tokenPresent = false,
            details = JSONObject().put("delaySeconds", delay).put("maxAutomaticAttempts", SamsungConnectionPolicy.MAX_INITIAL_PAIRING_RETRIES)
                .put("reason", reason).put("tokenWillBeSent", false))
        publishState(SamsungWifiState.Reconnecting(attempt, delay, "İlk TV bağlantısı yeniden deneniyor."))
        retryTask?.cancel(false)
        retryTask = scheduler.schedule({
            reconnectPending = false
            retryTask = null
            if (isCurrent(generation) && !approved && token.isNullOrBlank() && !channelConnected) {
                connectionInFlight = true
                log("initial_pairing_retry_attempt", "INFO",
                    "İlk eşleştirme yeniden bağlantı denemesi başladı; token gönderilmiyor.",
                    host = host, session = generation, attempt = attempt, tokenPresent = false,
                    details = JSONObject().put("delaySeconds", delay)
                        .put("wifiAvailable", diagnostics.currentWifiNetwork() != null))
                attemptConnect(generation)
            }
        }, delay.toLong(), TimeUnit.SECONDS)
    }

    @Synchronized
    private fun schedulePairingReconnect(generation: Long, reason: String) {
        if (!isCurrent(generation) || token.isNullOrBlank()) return
        if (reconnectPending) return
        reconnectPending = true
        connectionInFlight = false
        channelConnected = false
        val attempt = pairingRetryCount + 1
        val delay = SamsungConnectionPolicy.pairingRetryDelaySeconds(attempt)
        if (delay == null) {
            reconnectPending = false
            awaitingApproval = true
            log("pairing_retries_exhausted", "WARN",
                "Samsung TV eşleştirme onayı otomatik denemeler sonunda tamamlanmadı; kayıtlı token korunuyor. TV'de İzin Ver'i kontrol edip elle yeniden bağlan.",
                host = host, session = generation, attempt = pairingRetryCount, tokenPresent = true,
                details = JSONObject().put("maxAutomaticAttempts", SamsungConnectionPolicy.MAX_PAIRING_RETRIES)
                    .put("reason", reason))
            publishState(SamsungWifiState.WaitingForApproval)
            return
        }
        pairingRetryCount = attempt
        log("pairing_reconnect_scheduled", "WARN",
            "TV onayı bekleniyor; kayıtlı token korunarak yeniden bağlantı zamanlandı.",
            host = host, session = generation, attempt = attempt, tokenPresent = true,
            details = JSONObject().put("delaySeconds", delay).put("maxAutomaticAttempts", 5)
                .put("reason", reason).put("tokenWillBeReused", true))
        publishState(SamsungWifiState.WaitingForApproval)
        retryTask?.cancel(false)
        retryTask = scheduler.schedule({
            reconnectPending = false
            retryTask = null
            if (isCurrent(generation) && approved && !channelConnected) {
                connectionInFlight = true
                log("pairing_reconnect_attempt", "INFO",
                    "TV eşleştirme izni sonrası kayıtlı token ile yeniden bağlantı deneniyor.",
                    host = host, session = generation, attempt = attempt, tokenPresent = true,
                    details = JSONObject().put("delaySeconds", delay).put("wifiAvailable", diagnostics.currentWifiNetwork() != null))
                attemptConnect(generation)
            }
        }, delay.toLong(), TimeUnit.SECONDS)
    }

    private fun invalidateSession(generation: Long) {
        if (sessionId.compareAndSet(generation, generation + 1)) {
            cancelPendingTasks()
            channelConnected = false
            connectionInFlight = false
            awaitingApproval = false
            socket?.cancel()
            socket = null
        }
    }

    private fun keyPayload(code: String): String {
        val params = JSONObject()
            .put("Cmd", "Click")
            .put("DataOfCmd", code)
            .put("Option", "false")
            .put("TypeOfRemote", "SendRemoteKey")
        return JSONObject().put("method", "ms.remote.control").put("params", params).toString()
    }

    private fun enqueuePendingKey(code: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        var droppedExpired = 0
        synchronized(pendingKeyLock) {
            while (pendingKeys.isNotEmpty() && now - pendingKeys.peekFirst().queuedAtMs > pendingKeyTtlMs) {
                pendingKeys.removeFirst()
                droppedExpired++
            }
            while (pendingKeys.size >= maxPendingKeys) {
                pendingKeys.removeFirst()
                droppedExpired++
            }
            pendingKeys.addLast(PendingKey(code, now))
        }
        log("key_queued_for_reconnect", "INFO",
            "TV bağlantısı hazır olmadığı için tuş komutu kısa süreli kuyruğa alındı.",
            host = host, session = sessionId.get(), tokenPresent = !token.isNullOrBlank(),
            details = JSONObject().put("queueSize", synchronized(pendingKeyLock) { pendingKeys.size })
                .put("droppedExpiredOrOldestCount", droppedExpired).put("ttlMs", pendingKeyTtlMs))
        return true
    }

    private fun flushPendingKeys(webSocket: WebSocket, generation: Long, attemptId: Long) {
        val now = SystemClock.elapsedRealtime()
        val batch = mutableListOf<PendingKey>()
        var expired = 0
        synchronized(pendingKeyLock) {
            while (pendingKeys.isNotEmpty()) {
                val item = pendingKeys.removeFirst()
                if (now - item.queuedAtMs <= pendingKeyTtlMs) batch += item else expired++
            }
        }
        if (expired > 0) log("queued_keys_expired", "WARN",
            "Bağlantı geri gelene kadar zaman aşımına uğrayan eski tuş komutları atıldı.",
            host = host, session = generation, tokenPresent = !token.isNullOrBlank(),
            details = JSONObject().put("expiredCount", expired))
        var sentCount = 0
        for (index in batch.indices) {
            if (!isCurrentAttempt(generation, attemptId) || !channelConnected) {
                synchronized(pendingKeyLock) {
                    for (remaining in batch.size - 1 downTo index) {
                        if (now - batch[remaining].queuedAtMs <= pendingKeyTtlMs && pendingKeys.size < maxPendingKeys) {
                            pendingKeys.addFirst(batch[remaining])
                        }
                    }
                }
                log("queued_key_flush_interrupted", "WARN",
                    "Tuş kuyruğu gönderilirken bağlantı değişti; henüz gönderilmeyen komutlar saklandı.",
                    host = host, session = generation, tokenPresent = !token.isNullOrBlank(),
                    details = JSONObject().put("alreadySentCount", sentCount).put("remainingCount", batch.size - index))
                return
            }
            if (webSocket.send(keyPayload(batch[index].code))) {
                sentCount++
            } else {
                synchronized(pendingKeyLock) {
                    for (remaining in batch.size - 1 downTo index) {
                        if (pendingKeys.size < maxPendingKeys) pendingKeys.addFirst(batch[remaining])
                    }
                }
                log("queued_key_flush_failed", "WARN", "Bağlantı geri geldi ancak sıradaki komut gönderilemedi; kalan komutlar korunuyor.",
                    host = host, session = generation, tokenPresent = !token.isNullOrBlank(),
                    details = JSONObject().put("sentCount", sentCount).put("remainingCount", batch.size - index))
                scheduleReconnect(generation, "Bekleyen tuş komutları gönderilemedi.")
                return
            }
        }
        if (sentCount > 0) log("queued_keys_flushed", "INFO",
            "Bağlantı geri geldi; bekleyen tuş komutları TV'ye gönderildi.",
            host = host, session = generation, tokenPresent = !token.isNullOrBlank(),
            details = JSONObject().put("sentCount", sentCount).put("expiredCount", expired))
    }

    private fun schedulePairingTimeout(generation: Long, attemptId: Long, webSocket: WebSocket, reason: String) {
        pairingTimeoutTask?.cancel(false)
        pairingTimeoutTask = scheduler.schedule({
            if (!isCurrentAttempt(generation, attemptId) || !awaitingApproval) return@schedule
            awaitingApproval = false
            connectionInFlight = false
            channelConnected = false
            // A full user-approval timeout must stop automatic attempts. The saved
            // token is retained; a manual connect starts a fresh authorization flow.
            approved = false
            log("pairing_approval_timeout", "WARN",
                "Samsung TV eşleşme izni 60 saniye içinde tamamlanmadı; token korunuyor.",
                host = host, session = generation, tokenPresent = !token.isNullOrBlank(),
                details = JSONObject().put("attemptId", attemptId).put("reason", reason).put("timeoutMs", 60000))
            webSocket.close(4002, "Samsung pairing approval timeout")
            publishState(SamsungWifiState.Failed("TV ekranındaki İzin Ver onayı 60 saniyede gelmedi. Eşleşme token'ı silinmedi; TV açıkken yeniden bağlanabilirsin."))
        }, 60, TimeUnit.SECONDS)
    }

    fun onWifiNetworkLost() {
        wifiRestoreTask?.cancel(false)
        wifiRestoreTask = null
        val generation = sessionId.get()
        val hadSocket = socket != null || connectionInFlight
        val wasAwaitingApproval = awaitingApproval
        publishImeActive(false, "wifi_network_lost", generation)
        channelConnected = false
        connectionInFlight = false
        awaitingApproval = false
        activeAttemptId = attemptCounter.incrementAndGet() // invalidate callbacks from the lost network
        handshakeTask?.cancel(false)
        handshakeTask = null
        pairingTimeoutTask?.cancel(false)
        pairingTimeoutTask = null
        socket?.cancel()
        socket = null
        log("remote_wifi_network_lost", "WARN",
            "Telefonun yerel Wi-Fi ağı kayboldu; eski Samsung WebSocket geçersiz kılındı.",
            host = host, session = generation, tokenPresent = !token.isNullOrBlank(),
            details = JSONObject().put("hadSocketOrAttempt", hadSocket))
        if (approved) scheduleReconnect(generation, "Telefonun Wi-Fi ağı geçici olarak kayboldu.")
        else if (wasAwaitingApproval) publishState(SamsungWifiState.Failed(
            "Wi-Fi bağlantısı TV eşleştirme onayı sırasında kesildi. Token silinmedi; Wi-Fi geri geldikten sonra bağlantıyı yeniden başlat."
        ))
    }

    fun onWifiNetworkAvailable() {
        val generation = sessionId.get()
        if (!isCurrent(generation) || !approved || channelConnected || connectionInFlight || awaitingApproval) return
        retryTask?.cancel(false)
        retryTask = null
        reconnectPending = false
        wifiRestoreTask?.cancel(false)
        connectionInFlight = true
        log("remote_wifi_network_restored", "INFO",
            "Yerel Wi-Fi tekrar kullanılabilir; yönlendirme ve ağ arayüzünün kararlı hale gelmesi bekleniyor.",
            host = host, session = generation, tokenPresent = !token.isNullOrBlank(),
            details = JSONObject().put("stabilizationDelayMs", 1200).put("network", networkDetails()))
        wifiRestoreTask = scheduler.schedule({
            wifiRestoreTask = null
            if (isCurrent(generation) && approved && !channelConnected) {
                connectionInFlight = false
                log("wifi_restore_stabilized", "INFO",
                    "Wi-Fi yeniden bağlantısı için kararlılık aralığı tamamlandı.",
                    host = host, session = generation, tokenPresent = !token.isNullOrBlank(),
                    details = networkDetails())
                attemptConnect(generation)
            }
        }, SamsungConnectionPolicy.WIFI_RESTORE_STABILIZATION_MS, TimeUnit.MILLISECONDS)
    }

    fun sendKey(code: String): Boolean {
        val generation = sessionId.get()
        val ws = socket
        if (ws != null && channelConnected) {
            if (ws.send(keyPayload(code))) return true
            log("key_send_failed", "WARN", "Samsung WebSocket send() false döndürdü; eski kanal geçersiz sayıldı.",
                host = host, session = generation, tokenPresent = !token.isNullOrBlank(),
                details = JSONObject().put("socketPresent", true).put("attemptId", activeAttemptId))
            channelConnected = false
            connectionInFlight = false
            if (socket === ws) socket = null
            ws.cancel()
        }

        val canQueue = !token.isNullOrBlank() || awaitingApproval
        if (!canQueue || isTokenRejected()) {
            log("key_send_blocked", "WARN", "Tuş komutu gönderilemedi; henüz onaylı bir Samsung eşleşmesi yok.",
                host = host, session = generation, tokenPresent = !token.isNullOrBlank(),
                details = JSONObject().put("socketPresent", ws != null).put("channelConnected", channelConnected)
                    .put("awaitingApproval", awaitingApproval))
            return false
        }

        enqueuePendingKey(code)
        if (!connectionInFlight && approved) scheduleReconnect(generation, "Tuş basıldığında Samsung WebSocket bağlı değildi.")
        return true
    }

    fun disconnect(resetState: Boolean = true) {
        val generation = sessionId.incrementAndGet()
        publishImeActive(false, "manual_disconnect", generation)
        cancelPendingTasks()
        val hadSocket = socket != null
        log("manual_disconnect", "INFO", "Uygulama bağlantıyı kapattı.",
            host = host, session = generation, tokenPresent = !token.isNullOrBlank(),
            details = JSONObject().put("socketWasPresent", hadSocket))
        socket?.close(1000, "user disconnect")
        socket = null
        approved = false
        channelConnected = false
        connectionInFlight = false
        awaitingApproval = false
        pairingTimeoutTask?.cancel(false)
        pairingTimeoutTask = null
        synchronized(pendingKeyLock) { pendingKeys.clear() }
        connectedAtMs = 0L
        if (resetState) publishState(SamsungWifiState.Disconnected)
    }

    fun close() {
        closed = true
        val generation = sessionId.incrementAndGet()
        publishImeActive(false, "client_destroyed", generation)
        cancelPendingTasks()
        log(
            "client_destroyed",
            "INFO",
            "Samsung bağlantı istemcisi uygulama süreci kapanırken sonlandırılıyor.",
            host = host,
            session = generation,
            tokenPresent = !token.isNullOrBlank(),
            details = JSONObject().put("socketWasPresent", socket != null)
        )
        socket?.close(1000, "client closed")
        socket = null
        approved = false
        channelConnected = false
        connectionInFlight = false
        awaitingApproval = false
        pairingTimeoutTask?.cancel(false)
        pairingTimeoutTask = null
        scheduler.shutdownNow()
        remoteHttpBase.dispatcher.executorService.shutdown()
        remoteHttpBase.connectionPool.evictAll()
        infoHttpBase.dispatcher.executorService.shutdown()
        infoHttpBase.connectionPool.evictAll()
    }

    private fun cancelPendingTasks() {
        retryTask?.cancel(false)
        retryTask = null
        wifiRestoreTask?.cancel(false)
        wifiRestoreTask = null
        reconnectPending = false
        handshakeTask?.cancel(false)
        handshakeTask = null
        pairingTimeoutTask?.cancel(false)
        pairingTimeoutTask = null
    }

    private fun isCurrent(generation: Long): Boolean = !closed && sessionId.get() == generation

    private fun isCurrentAttempt(generation: Long, attemptId: Long): Boolean =
        isCurrent(generation) && activeAttemptId == attemptId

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
                    val ime = parseImeSupported(json, device)
                    imeSupported = ime
                    onImeSupported(ime)
                    val imeLabel = when (ime) {
                        true -> "Metin girişi destekleniyor"
                        false -> "Metin girişi TV tarafından desteklenmiyor"
                        null -> "Metin girişi desteği doğrulanamadı"
                    }
                    "${name} · ${model} · $imeLabel" + if (mac.isNotBlank()) " · MAC $mac" else ""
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

    private fun parseImeSupported(root: JSONObject, device: JSONObject): Boolean? {
        fun readFlag(value: Any?): Boolean? = when (value?.toString()?.trim()?.lowercase()) {
            "true", "1", "yes" -> true
            "false", "0", "no" -> false
            else -> null
        }

        readFlag(device.opt("ImeSyncedSupport"))?.let { return it }
        readFlag(root.opt("ImeSyncedSupport"))?.let { return it }

        val support = root.opt("isSupport")
        val supportObject = when (support) {
            is JSONObject -> support
            is String -> runCatching { JSONObject(support) }.getOrNull()
            else -> null
        }
        return readFlag(supportObject?.opt("ImeSyncedSupport"))
    }

    private fun publishImeActive(
        active: Boolean,
        tvEvent: String,
        generation: Long = sessionId.get(),
        attemptId: Long? = null
    ) {
        if (imeActive == active) return
        imeActive = active
        if (active && imeSupported != true) {
            imeSupported = true
            onImeSupported(true)
        }
        onKeyboardState(active)
        log(
            if (active) "tv_ime_started" else "tv_ime_ended",
            "INFO",
            if (active) "TV metin giriş ekranı algılandı; klavye modu açıldı."
            else "TV metin giriş ekranı kapandı; klavye modu kapatıldı.",
            host = host,
            session = generation,
            tokenPresent = !token.isNullOrBlank(),
            details = JSONObject()
                .put("tvEvent", tvEvent)
                .put("attemptId", attemptId ?: JSONObject.NULL)
                .put("imeSupported", imeSupported ?: JSONObject.NULL)
        )
    }

    private fun inputPayload(text: String): String {
        val encoded = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
        val params = JSONObject()
            .put("Cmd", encoded)
            .put("DataOfCmd", "base64")
            .put("TypeOfRemote", "SendInputString")
        return JSONObject().put("method", "ms.remote.control").put("params", params).toString()
    }

    /**
     * Samsung text input is sent as a complete UTF-8/Base64 snapshot each time.
     * Do not emit custom.remote.textReceived here: reference integrations have
     * observed that this compatibility broadcast can stop subsequent snapshots
     * from updating the focused field on some Tizen firmware. The TV-specific
     * SendInputString command is sufficient for the snapshot flow used here.
     */
    fun sendText(text: String): Boolean {
        val ws = socket
        if (ws == null || !channelConnected) {
            log(
                "ime_text_send_blocked",
                "WARN",
                "TV'ye metin gönderilemedi; Samsung WebSocket kanalı bağlı değil.",
                tokenPresent = !token.isNullOrBlank(),
                details = JSONObject()
                    .put("socketPresent", ws != null)
                    .put("channelConnected", channelConnected)
                    .put("imeSupported", imeSupported ?: JSONObject.NULL)
                    .put("imeActive", imeActive)
                    .put("characterCount", text.length)
            )
            return false
        }

        // Send the current full value, not just the last typed character. This
        // also lets an empty snapshot clear a field after the user deletes all text.
        val sent = runCatching { ws.send(inputPayload(text)) }.getOrDefault(false)
        log(
            if (sent) "ime_text_snapshot_queued" else "ime_text_snapshot_failed",
            if (sent) "INFO" else "WARN",
            if (sent) "Tam metin anlık görüntüsü WebSocket gönderim kuyruğuna alındı."
            else "Tam metin anlık görüntüsü WebSocket tarafından kabul edilmedi.",
            tokenPresent = !token.isNullOrBlank(),
            details = JSONObject()
                .put("characterCount", text.length)
                .put("utf8ByteCount", text.toByteArray(Charsets.UTF_8).size)
                .put("imeActive", imeActive)
                .put("imeSupported", imeSupported ?: JSONObject.NULL)
        )
        return sent
    }

    fun finishTextInput(): Boolean {
        val ws = socket
        if (ws == null || !channelConnected) {
            log("ime_input_finish_blocked", "WARN", "Metin girişi bitirilemedi; Samsung kanalı bağlı değil.")
            return false
        }
        val payload = JSONObject()
            .put("method", "ms.remote.control")
            .put("params", JSONObject().put("TypeOfRemote", "SendInputEnd"))
            .toString()
        val sent = runCatching { ws.send(payload) }.getOrDefault(false)
        log(
            if (sent) "ime_input_finished_queued" else "ime_input_finish_failed",
            if (sent) "INFO" else "WARN",
            if (sent) "SendInputEnd WebSocket gönderim kuyruğuna alındı."
            else "SendInputEnd WebSocket tarafından kabul edilmedi."
        )
        return sent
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
