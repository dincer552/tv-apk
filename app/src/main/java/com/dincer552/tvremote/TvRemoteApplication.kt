package com.dincer552.tvremote

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * Keeps the Samsung remote session and Wi-Fi monitor outside Activity lifetime.
 * A configuration change or Activity recreation must not close the TV WebSocket.
 */
class TvRemoteApplication : Application() {
    lateinit var wifiDiagnostics: WifiDiagnostics
        private set
    lateinit var wifiClient: SamsungWifiClient
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val wifiPreferences by lazy { getSharedPreferences("tv_wifi_profile", MODE_PRIVATE) }

    @Volatile private var currentState: SamsungWifiState = SamsungWifiState.Disconnected
    @Volatile private var currentTvInfo: String? = null
    @Volatile private var currentKeyboardActive = false
    @Volatile private var currentImeSupported: Boolean? = null
    @Volatile private var stateObserver: ((SamsungWifiState) -> Unit)? = null
    @Volatile private var tvInfoObserver: ((String?) -> Unit)? = null
    @Volatile private var keyboardObserver: ((Boolean) -> Unit)? = null
    @Volatile private var imeSupportObserver: ((Boolean?) -> Unit)? = null
    @Volatile private var diagnosticsObserver: (() -> Unit)? = null
    @Volatile private var pairingObserver: ((Boolean, Boolean) -> Unit)? = null
    @Volatile private var observerOwner: Any? = null

    override fun onCreate() {
        super.onCreate()

        wifiDiagnostics = WifiDiagnostics(this) {
            mainHandler.post { diagnosticsObserver?.invoke() }
        }
        wifiDiagnostics.startNetworkMonitoring()

        // Retention runs every day, including when the app is not foregrounded.
        val logCleanup = PeriodicWorkRequestBuilder<DailyLogCleanupWorker>(24, TimeUnit.HOURS).build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "tv-daily-log-retention",
            ExistingPeriodicWorkPolicy.KEEP,
            logCleanup
        )

        wifiClient = SamsungWifiClient(
            diagnostics = wifiDiagnostics,
            isTokenRejected = { wifiPreferences.getBoolean("token_rejected", false) },
            onTokenRejected = { rejected ->
                wifiPreferences.edit().putBoolean("token_rejected", rejected).commit()
                publishPairingStatus()
            },
            onState = { state ->
                currentState = state
                val level = when (state) {
                    SamsungWifiState.Connected -> "INFO"
                    is SamsungWifiState.Failed -> "ERROR"
                    is SamsungWifiState.Reconnecting -> "WARN"
                    else -> "DEBUG"
                }
                val message = when (state) {
                    SamsungWifiState.Disconnected -> "Uygulama durumu: bağlantı kesik."
                    SamsungWifiState.Connecting -> "Uygulama durumu: Samsung TV'ye bağlanıyor."
                    SamsungWifiState.WaitingForApproval -> "Uygulama durumu: TV eşleşme izni bekleniyor."
                    SamsungWifiState.Connected -> "Uygulama durumu: Samsung kanalı bağlı."
                    is SamsungWifiState.Reconnecting -> "Uygulama durumu: otomatik yeniden bağlanıyor; deneme ${state.attempt}, ${state.delaySeconds} saniye."
                    is SamsungWifiState.Failed -> "Uygulama durumu: bağlantı hatası - ${state.reason}"
                }
                wifiDiagnostics.record(
                    event = "ui_connection_state",
                    level = level,
                    message = message,
                    host = wifiPreferences.getString("host", null),
                    tokenPresent = !wifiPreferences.getString("token", null).isNullOrBlank()
                )
                mainHandler.post { stateObserver?.invoke(state) }
            },
            onToken = { token ->
                if (token.isNotBlank()) {
                    val persisted = wifiPreferences.edit()
                        .putString("token", token)
                        .putBoolean("token_rejected", false)
                        .commit()
                    wifiDiagnostics.record(
                        event = "pairing_token_persisted",
                        level = if (persisted) "INFO" else "ERROR",
                        message = if (persisted) "TV'nin eşleşme token'ı uygulama seviyesinde kalıcı olarak saklandı."
                            else "TV token'ı alındı ancak kalıcı depoya yazılamadı.",
                        host = wifiPreferences.getString("host", null),
                        tokenPresent = true,
                        details = org.json.JSONObject().put("persisted", persisted).put("tokenValueLogged", false)
                    )
                    publishPairingStatus()
                }
            },
            onTvInfo = { info ->
                currentTvInfo = info
                mainHandler.post { tvInfoObserver?.invoke(info) }
            },
            onKeyboardState = { active ->
                currentKeyboardActive = active
                mainHandler.post { keyboardObserver?.invoke(active) }
            },
            onImeSupported = { supported ->
                currentImeSupported = supported
                mainHandler.post { imeSupportObserver?.invoke(supported) }
            }
        )

        wifiDiagnostics.setWifiNetworkObserver { available ->
            if (available) wifiClient.onWifiNetworkAvailable()
            else wifiClient.onWifiNetworkLost()
        }

        val savedHost = wifiPreferences.getString("host", null)
        val savedToken = wifiPreferences.getString("token", null)
        if (!savedHost.isNullOrBlank() && !savedToken.isNullOrBlank()) {
            wifiDiagnostics.record(
                "app_restore_saved_pairing",
                "INFO",
                "Uygulama süreci başladı; daha önce onaylanmış Samsung eşleşmesi uygulama seviyesinde geri yükleniyor.",
                host = savedHost,
                tokenPresent = true
            )
            mainHandler.postDelayed({ wifiClient.connect(savedHost, savedToken) }, 700)
        } else {
            wifiDiagnostics.record(
                "app_start_without_pairing",
                "INFO",
                "Otomatik Samsung bağlantısı için kayıtlı eşleşme token'ı bulunamadı.",
                host = savedHost,
                tokenPresent = false
            )
        }
    }

    fun attach(
        owner: Any,
        onState: (SamsungWifiState) -> Unit,
        onTvInfo: (String?) -> Unit,
        onKeyboardState: (Boolean) -> Unit,
        onImeSupported: (Boolean?) -> Unit,
        onDiagnosticsChanged: () -> Unit,
        onPairingChanged: (Boolean, Boolean) -> Unit
    ) {
        observerOwner = owner
        stateObserver = onState
        tvInfoObserver = onTvInfo
        keyboardObserver = onKeyboardState
        imeSupportObserver = onImeSupported
        diagnosticsObserver = onDiagnosticsChanged
        pairingObserver = onPairingChanged
        wifiDiagnostics.setOnChanged { mainHandler.post { diagnosticsObserver?.invoke() } }

        onState(currentState)
        onTvInfo(currentTvInfo)
        onKeyboardState(currentKeyboardActive)
        onImeSupported(currentImeSupported)
        onPairingChanged(
            !wifiPreferences.getString("token", null).isNullOrBlank(),
            wifiPreferences.getBoolean("token_rejected", false)
        )
    }

    fun detach(owner: Any) {
        if (observerOwner !== owner) return
        observerOwner = null
        stateObserver = null
        tvInfoObserver = null
        keyboardObserver = null
        imeSupportObserver = null
        diagnosticsObserver = null
        pairingObserver = null
        wifiDiagnostics.setOnChanged {}
    }

    fun refreshPairingStatus() {
        publishPairingStatus()
    }

    private fun publishPairingStatus() {
        val hasToken = !wifiPreferences.getString("token", null).isNullOrBlank()
        val rejected = wifiPreferences.getBoolean("token_rejected", false)
        mainHandler.post { pairingObserver?.invoke(hasToken, rejected) }
    }
}
