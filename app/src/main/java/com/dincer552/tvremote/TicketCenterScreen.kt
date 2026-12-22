package com.dincer552.tvremote

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.border
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream

private fun ticketImageName(context: Context, uri: Uri): String {
    val rawName = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull().orEmpty().ifBlank { "ticket-image.jpg" }
    val safe = rawName.substringAfterLast('/').substringAfterLast('\\')
        .replace(Regex("[^A-Za-z0-9._-]"), "_").take(90)
    return if (safe.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg")) safe
        else safe.substringBeforeLast('.', safe) + ".jpg"
}

private fun copyTicketImageToCache(context: Context, uri: Uri): File {
    val resolver = context.contentResolver
    val file = File.createTempFile("ticket-image-", ".source", context.cacheDir)

    fun copyStream(input: InputStream) {
        input.use { source ->
            FileOutputStream(file).use { target ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= 50L * 1024 * 1024) {
                        "Seçilen resim 50 MB sınırını aşıyor."
                    }
                    target.write(buffer, 0, count)
                }
            }
        }
    }

    try {
        // Android Photo Picker and document providers may expose different descriptor APIs.
        val stream = runCatching { resolver.openInputStream(uri) }.getOrNull()
        if (stream != null) {
            copyStream(stream)
        } else {
            val asset = runCatching { resolver.openAssetFileDescriptor(uri, "r") }.getOrNull()
            if (asset != null) {
                asset.use { copyStream(it.createInputStream()) }
            } else {
                val descriptor = runCatching { resolver.openFileDescriptor(uri, "r") }.getOrNull()
                    ?: error("Fotoğraf sağlayıcısı dosyayı açamadı.")
                descriptor.use { copyStream(FileInputStream(it.fileDescriptor)) }
            }
        }
        require(file.length() > 0L) { "Seçilen resim boş görünüyor." }
        return file
    } catch (error: Exception) {
        file.delete()
        throw IllegalStateException(
            "Seçilen fotoğrafa erişilemiyor. Galeriden tekrar seçin.", error
        )
    }
}

private fun prepareTicketImage(context: Context, uri: Uri): TicketApiClient.TicketAttachment {
    val source = copyTicketImageToCache(context, uri)
    try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) {
            "Seçilen dosya geçerli bir resim değil."
        }

        var sample = 1
        while (bounds.outWidth / sample > 2048 || bounds.outHeight / sample > 2048) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeFile(source.absolutePath, options)
            ?: error("Seçilen resim çözümlenemedi.")

        var bitmap = decoded
        var output = ByteArray(0)
        try {
            for (attempt in 0..6) {
                val quality = (86 - attempt * 7).coerceAtLeast(44)
                val stream = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)
                output = stream.toByteArray()
                if (output.size <= 1_250_000) break
                if (bitmap.width <= 640 || bitmap.height <= 640) break
                val nextWidth = (bitmap.width * 0.78f).toInt().coerceAtLeast(640)
                val nextHeight = (bitmap.height * 0.78f).toInt().coerceAtLeast(640)
                val smaller = Bitmap.createScaledBitmap(bitmap, nextWidth, nextHeight, true)
                if (bitmap !== decoded) bitmap.recycle()
                bitmap = smaller
            }
        } finally {
            if (bitmap !== decoded) bitmap.recycle()
            decoded.recycle()
        }
        require(output.isNotEmpty() && output.size <= 1_250_000) {
            "Resim 1,25 MB sınırına sıkıştırılamadı. Daha küçük bir resim seçin."
        }
        return TicketApiClient.TicketAttachment(ticketImageName(context, uri), "image/jpeg", output)
    } finally {
        source.delete()
    }
}

private const val TICKET_CACHE_PREFS = "tv_ticket_center_cache_v1"
private const val TICKET_CACHE_KEY = "ticket_list_cache"

@Composable
private fun TicketDetailSection(title: String, content: @Composable () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(title, fontSize = 12.sp, color = Color(0xFF666666), modifier = Modifier.padding(bottom = 6.dp))
        content()
        Divider(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
    }
}

private val TcBg = Color(0xFFEEEEEE)
private val TcPanel = Color(0xFFFFFFFF)
private val TcSurface = Color(0xFFFFFFFF)
private val TcSurfaceAlt = Color(0xFFE5E7EA)
private val TcInk = Color(0xFF171717)
private val TcMuted = Color(0xFF70757A)
private val TcAccent = Color(0xFF087CF0)
private val TcBlue = Color(0xFF087CF0)
private val TcGreen = Color(0xFF20A879)
private val TcError = Color(0xFFB3261E)
private val TcStroke = Color(0xFFD9DDE1)

private enum class TcScreen { ENROLLMENT, LIST, DETAIL, TICKET_LIST }

private enum class TicketListCategory { ACTIVE, RESOLVED, UNANSWERED }

@Composable
fun TicketCenterScreen(
    context: Context,
    diagnostics: WifiDiagnostics,
    tvHost: String,
    savedTokenPresent: Boolean,
    savedTokenRejected: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val traceHost by rememberUpdatedState(tvHost)
    val traceTokenPresent by rememberUpdatedState(savedTokenPresent)
    val client = remember(context) {
        TicketApiClient(context, onTrace = { event, level, message, details ->
            diagnostics.record(
                event, level, message,
                host = traceHost.takeIf { it.isNotBlank() },
                tokenPresent = traceTokenPresent,
                details = details
            )
        })
    }
    DisposableEffect(client) { onDispose { client.close() } }

    val prefs = context.getSharedPreferences(TICKET_CACHE_PREFS, Context.MODE_PRIVATE)

    var connecting by remember { mutableStateOf(false) }
    var aiPassword by remember { mutableStateOf("") }
    var connectionError by remember { mutableStateOf<String?>(null) }
    var runtimeLoading by remember { mutableStateOf(false) }
    var runtimeError by remember { mutableStateOf<String?>(null) }
    var runtimeWorkerEnabled by remember { mutableStateOf<Boolean?>(null) }
    var runtimeGatewayConfigured by remember { mutableStateOf<Boolean?>(null) }
    var qoderLastResult by remember { mutableStateOf("Henüz doğrulanmadı") }
    var qoderCliVersion by remember { mutableStateOf("Bilinmiyor") }
    var qoderProvider by remember { mutableStateOf("Sunucu bildirmiyor") }
    var qoderModel by remember { mutableStateOf("Sunucu bildirmiyor") }
    var qoderLastResultAt by remember { mutableStateOf<String?>(null) }
    var activePage by remember { mutableStateOf<TicketPage?>(null) }
    var historyPage by remember { mutableStateOf<TicketPage?>(null) }
    var savedDrafts by remember { mutableStateOf<List<TicketDraft>>(emptyList()) }
    var draftsLoading by remember { mutableStateOf(false) }
    var processingDraftId by remember { mutableStateOf<String?>(null) }
    var ticketListCategory by remember { mutableStateOf<TicketListCategory?>(null) }
    var loadingLists by remember { mutableStateOf(false) }
    var listError by remember { mutableStateOf<String?>(null) }
    var detail by remember { mutableStateOf<TicketDetail?>(null) }
    var detailLoading by remember { mutableStateOf(false) }
    var selectedWorkflowStage by remember { mutableStateOf<TicketWorkflowStage?>(null) }
    var ticketEvents by remember { mutableStateOf<TicketEvents?>(null) }
    var replyNote by remember { mutableStateOf("") }
    var replying by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var cancellingTicketId by remember { mutableStateOf<String?>(null) }

    var description by remember { mutableStateOf("") }
    var dailyLogDays by remember { mutableStateOf<List<DailyLogDay>>(emptyList()) }
    var dailyLogDaysLoading by remember { mutableStateOf(false) }
    var dailyLogDaysError by remember { mutableStateOf<String?>(null) }
    var dailyLogPickerExpanded by remember { mutableStateOf(false) }
    var selectedLogDate by remember { mutableStateOf<String?>(null) }
    var dailyLogUploadState by remember { mutableStateOf("idle") }
    var dailyLogUploadMessage by remember { mutableStateOf<String?>(null) }
    var dailyLogUploadProgress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var verifiedLogUpload by remember { mutableStateOf<VerifiedLogUpload?>(null) }
    var selectedImages by remember { mutableStateOf<List<Uri>>(emptyList()) }
    val ticketImagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(maxItems = 4)
    ) { picked ->
        picked.forEach { uri ->
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }
        selectedImages = (selectedImages + picked).distinct().take(4)
        actionError = null
    }
    val ticketScope = rememberCoroutineScope()
    var creatingTicket by remember { mutableStateOf(false) }
    var ticketSubmitMessage by remember { mutableStateOf<String?>(null) }
    var uploadProgress by remember { mutableStateOf<Float?>(null) }

    val shouldEnroll = !TicketDeviceKeys.isRegistered(context)
    var screen by remember { mutableStateOf(if (shouldEnroll) TcScreen.ENROLLMENT else TcScreen.LIST) }

    val appVersion = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "?"
    }

    fun saveCache(active: TicketPage, history: TicketPage) {
        val root = JSONObject()
            .put("active", JSONArray(active.items.map { it.toCacheJson() }))
            .put("history", JSONArray(history.items.map { it.toCacheJson() }))
            .put("savedAt", System.currentTimeMillis())
        prefs.edit().putString(TICKET_CACHE_KEY, root.toString()).apply()
    }

    fun loadCache(): Pair<TicketPage, TicketPage>? = runCatching {
        val root = JSONObject(prefs.getString(TICKET_CACHE_KEY, "") ?: "{}")
        fun page(name: String): TicketPage {
            val array = root.optJSONArray(name) ?: JSONArray()
            val items = (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.toTicket() }
            return TicketPage(items, items.size)
        }
        Pair(page("active"), page("history"))
    }.getOrNull()

    fun refreshRuntimeStatus() {
        if (!TicketDeviceKeys.isRegistered(context)) return
        runtimeLoading = true
        runtimeError = null

        val recentTickets = (activePage?.items.orEmpty() + historyPage?.items.orEmpty())
            .distinctBy { it.ticket_id }
            .sortedByDescending { it.updated_at ?: it.created_at ?: "" }
            .take(5)

        var pending = if (recentTickets.isEmpty()) 1 else 2
        fun finishPart() {
            pending -= 1
            if (pending <= 0) runtimeLoading = false
        }

        client.serverHealth(object : TicketApiClient.Callback<TicketServerHealth> {
            override fun onSuccess(data: TicketServerHealth) {
                runtimeWorkerEnabled = data.workerEnabled
                runtimeGatewayConfigured = data.aiGatewayConfigured
                if (!data.ok) runtimeError = "VM sağlık kontrolü hazır yanıt vermedi."
                finishPart()
            }

            override fun onFailure(error: TicketApiException) {
                runtimeWorkerEnabled = null
                runtimeGatewayConfigured = null
                runtimeError = error.message
                finishPart()
            }
        })

        if (recentTickets.isEmpty()) {
            qoderLastResult = "Henüz ticket / Qoder kaydı yok"
            qoderCliVersion = "Bilinmiyor"
            qoderProvider = "Sunucu bildirmiyor"
            qoderModel = "Sunucu bildirmiyor"
            qoderLastResultAt = null
            finishPart()
            return
        }

        fun inspectRecentTicket(index: Int) {
            if (index >= recentTickets.size) {
                qoderLastResult = "Son 5 ticket içinde Qoder çağrısı kaydı yok"
                qoderCliVersion = "Bilinmiyor"
                qoderProvider = "Sunucu bildirmiyor"
                qoderModel = "Sunucu bildirmiyor"
                qoderLastResultAt = null
                finishPart()
                return
            }

            val ticket = recentTickets[index]
            client.events(ticket.ticket_id, 0L, 100, object : TicketApiClient.Callback<TicketEvents> {
                override fun onSuccess(data: TicketEvents) {
                    val startIndex = data.items.indexOfLast {
                        it.optString("type") == "qoder_session_started"
                    }
                    if (startIndex < 0) {
                        inspectRecentTicket(index + 1)
                        return
                    }

                    val start = data.items[startIndex]
                    val startPayload = start.optJSONObject("payload_redacted") ?: JSONObject()
                    fun safeInfo(vararg keys: String): String? {
                        for (key in keys) {
                            val value = startPayload.optString(key).trim()
                            if (value.isNotEmpty() && value != "null" && value != "None") {
                                return value.take(100)
                            }
                        }
                        return null
                    }

                    qoderCliVersion = safeInfo("qodercli_version") ?: "Bilinmiyor"
                    qoderProvider = safeInfo("provider", "provider_name") ?: "Sunucu bildirmiyor"
                    qoderModel = safeInfo("model_name", "model", "model_id") ?: "Sunucu bildirmiyor"

                    val finished = data.items.drop(startIndex + 1).lastOrNull {
                        it.optString("type") == "qoder_execution_finished"
                    }
                    val runnerError = data.items.drop(startIndex + 1).lastOrNull {
                        it.optString("type") == "qoder_runner_error"
                    }

                    qoderLastResultAt = finished?.optString("created_at")?.takeIf { it.isNotBlank() }
                        ?: start.optString("created_at").takeIf { it.isNotBlank() }

                    qoderLastResult = when {
                        runnerError != null && finished == null -> "Qoder çalıştırıcısı hata verdi"
                        finished == null -> "Qoder çalışıyor; sonuç bekleniyor"
                        (finished.optJSONObject("payload_redacted") ?: JSONObject()).optBoolean("is_error", false) ->
                            "Son Qoder isteği hata verdi"
                        else -> "Son Qoder isteğinde model yanıtı alındı"
                    }
                    finishPart()
                }

                override fun onFailure(error: TicketApiException) {
                    inspectRecentTicket(index + 1)
                }
            })
        }

        inspectRecentTicket(0)
    }

    fun refreshLists() {
        loadingLists = true
        listError = null
        client.tickets("active", 100, object : TicketApiClient.Callback<TicketPage> {
            override fun onSuccess(data: TicketPage) {
                activePage = data
                client.tickets("history", 100, object : TicketApiClient.Callback<TicketPage> {
                    override fun onSuccess(history: TicketPage) {
                        historyPage = history
                        loadingLists = false
                        saveCache(data, history)
                        refreshRuntimeStatus()
                    }
                    override fun onFailure(error: TicketApiException) {
                        loadingLists = false
                        if (historyPage == null) listError = error.message
                if (error.httpCode == 401 || error.httpCode == 403) {
                    screen = TcScreen.ENROLLMENT
                    connectionError = error.message
                }
                    }
                })
            }
            override fun onFailure(error: TicketApiException) {
                loadingLists = false
                if (activePage == null) listError = error.message
                if (error.httpCode == 401 || error.httpCode == 403) {
                    screen = TcScreen.ENROLLMENT
                    connectionError = error.message
                }
            }
        })
    }

    fun refreshDetail() {
        val uuid = detail?.ticket?.ticket_id?.takeIf { it.isNotBlank() } ?: return
        detailLoading = true
        client.ticket(uuid, object : TicketApiClient.Callback<TicketDetail> {
            override fun onSuccess(data: TicketDetail) {
                detail = data
                detailLoading = false
                val previous = ticketEvents
                client.events(uuid, previous?.next_after ?: 0L, 100,
                    object : TicketApiClient.Callback<TicketEvents> {
                        override fun onSuccess(data: TicketEvents) {
                            val merged = (previous?.items.orEmpty() + data.items)
                                .distinctBy { it.optLong("rowid", 0L) }
                            ticketEvents = TicketEvents(merged, data.next_after)
                        }
                        override fun onFailure(error: TicketApiException) { actionError = error.message }
                    })
            }
            override fun onFailure(error: TicketApiException) {
                detailLoading = false
                actionError = error.message
            }
        })
    }

    fun openTicket(ticket: Ticket) {
        selectedWorkflowStage = null
        detail = TicketDetail(ticket, emptyList(), emptyList(), emptyList())
        ticketEvents = null
        replyNote = ""
        actionError = null
        screen = TcScreen.DETAIL
        refreshDetail()
    }

    LaunchedEffect(screen, detail?.ticket?.ticket_id) {
        if (screen == TcScreen.DETAIL && detail?.ticket?.ticket_id != null) {
            while (true) {
                kotlinx.coroutines.delay(5000)
                if (!detailLoading) refreshDetail()
            }
        }
    }

    LaunchedEffect(Unit) {
        val cached = loadCache()
        if (cached != null) {
            activePage = cached.first
            historyPage = cached.second
        }
    }

    @Composable
    fun EnrollmentScreen() {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("AI Hata Çözüm Merkezi", style = MaterialTheme.typography.titleLarge, color = TcInk)
            Spacer(Modifier.height(8.dp))
            Text("VM yapay zekâ bağlantısı", color = TcMuted, fontSize = 14.sp)
            Spacer(Modifier.height(22.dp))
            Surface(
                color = TcPanel,
                shape = RoundedCornerShape(18.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, TcStroke),
                modifier = Modifier.fillMaxWidth().padding(4.dp)
            ) {
                Column(Modifier.padding(18.dp)) {
                    Text(
                        "AI'ye bağlan",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = TcInk
                    )
                    Text(
                        "SSH üzerinden VM'ye bir kez kaydettiğin ortak AI erişim parolasını gir. " +
                            "Parola bu telefonda saklanmaz. Doğrulama başarılı olunca 12 saatlik güvenli oturum açılır.",
                        fontSize = 12.sp,
                        color = TcMuted,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                    OutlinedTextField(
                        value = aiPassword,
                        onValueChange = { aiPassword = it.take(128); connectionError = null },
                        label = { Text("AI erişim parolası") },
                        singleLine = true,
                        enabled = !connecting,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth().padding(top = 18.dp),
                        textStyle = TextStyle(fontSize = 14.sp, color = TcInk),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = TcInk, unfocusedTextColor = TcInk,
                            focusedBorderColor = TcAccent, unfocusedBorderColor = TcStroke,
                            focusedLabelColor = TcAccent, unfocusedLabelColor = TcMuted,
                            cursorColor = TcAccent
                        )
                    )
                    if (connectionError != null) {
                        Text(
                            connectionError!!,
                            color = TcError,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(top = 10.dp)
                        )
                    }
                    Button(
                        onClick = {
                            if (connecting || aiPassword.isBlank()) return@Button
                            connecting = true
                            connectionError = null
                            val submittedPassword = aiPassword
                            client.authenticateAi(
                                submittedPassword,
                                callback = object : TicketApiClient.Callback<AiGatewaySession> {
                                    override fun onSuccess(data: AiGatewaySession) {
                                        connecting = false
                                        aiPassword = ""
                                        runCatching {
                                            TicketDeviceKeys.storeAccessToken(context, data.accessToken)
                                            TicketDeviceKeys.markRegistered(context)
                                        }.onSuccess {
                                            diagnostics.record(
                                                "ai_gateway_connected", "INFO",
                                                "TV Kumanda VM AI Gateway oturumu açıldı.",
                                                details = JSONObject().put("expiresAt", data.expiresAt)
                                            )
                                            screen = TcScreen.LIST
                                        }.onFailure { error ->
                                            TicketDeviceKeys.clearAccessToken(context)
                                            connectionError = "Güvenli oturum bu telefona kaydedilemedi: " +
                                                (error.message ?: error.javaClass.simpleName)
                                        }
                                    }

                                    override fun onFailure(error: TicketApiException) {
                                        connecting = false
                                        aiPassword = ""
                                        connectionError = error.message
                                        diagnostics.record(
                                            "ai_gateway_login_failed", "WARNING",
                                            "TV Kumanda AI Gateway bağlantısı reddedildi.",
                                            details = JSONObject().put("httpCode", error.httpCode ?: JSONObject.NULL)
                                        )
                                    }
                                }
                            )
                        },
                        enabled = !connecting && aiPassword.length >= 10,
                        colors = ButtonDefaults.buttonColors(containerColor = TcAccent, disabledContainerColor = TcSurfaceAlt),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().padding(top = 16.dp).height(50.dp)
                    ) {
                        if (connecting) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
                            Spacer(Modifier.width(8.dp))
                            Text("BAĞLANILIYOR…")
                        } else {
                            Text("AI'YE BAĞLAN")
                        }
                    }
                    Text(
                        "Cihaz özel anahtarı Android Keystore'da kalır. Oturum anahtarı telefonda şifreli saklanır; " +
                            "Qoder Worker'a yalnızca yetkili görev istekleri gönderilir.",
                        fontSize = 10.sp,
                        color = TcMuted,
                        modifier = Modifier.padding(top = 14.dp)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                        horizontalArrangement = Arrangement.Center
                    ) {
                        TextButton(onClick = onBack) { Text("İPTAL", color = TcMuted) }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Text("Sunucu: https://tickets.dinceryuksek.com", fontSize = 11.sp, color = TcMuted)
        }
    }

    @Composable
    fun CountChip(label: String, count: Int, color: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
        Surface(
            color = color.copy(alpha = 0.13f),
            shape = RoundedCornerShape(14.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, color.copy(alpha = 0.55f)),
            modifier = modifier.fillMaxWidth().clickable(onClick = onClick)
        ) {
            Column(Modifier.padding(horizontal = 8.dp, vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(label, fontSize = 10.sp, color = color, fontWeight = FontWeight.SemiBold)
                Text(count.toString(), fontSize = 20.sp, color = TcInk, fontWeight = FontWeight.Bold)
            }
        }
    }

    @Composable
    fun StatusChip(status: String) {
        val color = Color(TicketStatus.color(status))
        Box(modifier = Modifier.clip(RoundedCornerShape(20.dp)).background(color.copy(alpha = 0.18f))
            .border(1.dp, color.copy(alpha = 0.6f), RoundedCornerShape(20.dp))) {
            Text(TicketStatus.label(status), fontSize = 11.sp, color = color,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp))
        }
    }

    @Composable
    fun TicketSection(title: String, content: @Composable () -> Unit) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = TcInk)
                Spacer(Modifier.weight(1f))
                Text("›", fontSize = 22.sp, color = TcAccent)
            }
            Spacer(Modifier.height(8.dp))
            content()
        }
    }

    @Composable
    fun TicketRow(ticket: Ticket, onClick: () -> Unit) {
        Surface(
            color = TcSurface,
            shape = RoundedCornerShape(15.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, TcStroke),
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp).clickable(onClick = onClick)
        ) {
            Row(Modifier.padding(13.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(40.dp).clip(RoundedCornerShape(12.dp))
                        .background(if (TicketStatus.isActive(ticket.status)) TcBlue.copy(alpha = .15f) else TcAccent.copy(alpha = .15f)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(if (TicketStatus.isActive(ticket.status)) "◌" else "✓",
                        color = if (TicketStatus.isActive(ticket.status)) TcBlue else TcGreen, fontSize = 22.sp)
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(ticket.title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = TcInk, maxLines = 2)
                    Text("Uygulama: ${ticket.app_version ?: "-"}  •  ${ticket.updated_at ?: ticket.created_at ?: "-"}",
                        fontSize = 11.sp, color = TcMuted, maxLines = 1)
                }
                Text("›", fontSize = 26.sp, color = TcMuted, modifier = Modifier.padding(start = 8.dp))
            }
        }
    }

    fun refreshDrafts() {
        draftsLoading = true
        client.drafts(object : TicketApiClient.Callback<List<TicketDraft>> {
            override fun onSuccess(data: List<TicketDraft>) {
                savedDrafts = data
                draftsLoading = false
            }
            override fun onFailure(error: TicketApiException) {
                draftsLoading = false
                if (error.httpCode == 401 || error.httpCode == 403) {
                    screen = TcScreen.ENROLLMENT
                    connectionError = error.message
                } else actionError = error.message
            }
        })
    }

    fun refreshDailyLogDays() {
        if (dailyLogDaysLoading) return
        dailyLogDaysLoading = true
        dailyLogDaysError = null
        ticketScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    diagnostics.flushDailyLogs(15_000)
                    diagnostics.availableLogDays()
                }
            }
            result.fold(
                onSuccess = { days ->
                    dailyLogDays = days
                    if (selectedLogDate != null && days.none { it.date == selectedLogDate }) {
                        selectedLogDate = null
                        verifiedLogUpload = null
                    }
                    dailyLogDaysLoading = false
                },
                onFailure = { error ->
                    dailyLogDaysLoading = false
                    dailyLogDaysError = error.message ?: "Günlük log arşivi okunamadı."
                }
            )
        }
    }

    fun formatLogBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(java.util.Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    LaunchedEffect(screen) {
        if (screen == TcScreen.LIST) {
            refreshLists()
            refreshDailyLogDays()
            refreshDrafts()
        }
    }

    fun applyVerifiedLogOutput(date: String, output: androidx.work.Data): Boolean {
        if (!output.getBoolean("verified", false)) return false
        val digest = output.getString("sha256").orEmpty()
        val uploadId = output.getString("upload_id").orEmpty()
        if (uploadId.isBlank() || digest.length != 64) return false
        val count = output.getLong("accepted_events", 0)
        val size = output.getLong("compressed_bytes", 0)
        dailyLogUploadState = "verified"
        verifiedLogUpload = VerifiedLogUpload(
            uploadId = uploadId,
            localDate = date,
            compressedBytes = size,
            uncompressedBytes = output.getLong("uncompressed_bytes", 0),
            acceptedEvents = count,
            sha256 = digest
        )
        dailyLogUploadMessage = "VM doğruladı · $count olay · ${formatLogBytes(size)} · SHA-256 ${digest.take(12)}…"
        dailyLogUploadProgress = null
        return true
    }

    fun startDailyLogUpload(date: String) {
        if (dailyLogUploadState == "uploading") return
        dailyLogUploadState = "uploading"
        dailyLogUploadMessage = "Günlük arşiv hazırlanıyor…"
        dailyLogUploadProgress = 0 to 1
        ticketScope.launch {
            val workManager = androidx.work.WorkManager.getInstance(context)
            val uniqueName = "daily-log-upload-$date"
            val existingResult = withContext(Dispatchers.IO) {
                runCatching { workManager.getWorkInfosForUniqueWork(uniqueName).get() }
            }
            if (existingResult.isFailure) {
                dailyLogUploadState = "failed"
                dailyLogUploadMessage = "Arka plan yükleme durumu okunamadı."
                dailyLogUploadProgress = null
                return@launch
            }
            val workInfos = existingResult.getOrThrow()
            val active = workInfos.firstOrNull { info ->
                info.state in setOf(
                    androidx.work.WorkInfo.State.ENQUEUED,
                    androidx.work.WorkInfo.State.RUNNING,
                    androidx.work.WorkInfo.State.BLOCKED
                )
            }
            val workId = if (active != null) {
                active.id
            } else {
                val request = androidx.work.OneTimeWorkRequestBuilder<DailyLogUploadWorker>()
                    .setInputData(
                        androidx.work.Data.Builder()
                            .putString(DailyLogUploadWorker.KEY_DATE, date)
                            .build()
                    )
                    .setConstraints(
                        androidx.work.Constraints.Builder()
                            .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
                            .build()
                    )
                    .setBackoffCriteria(
                        androidx.work.BackoffPolicy.EXPONENTIAL,
                        30,
                        java.util.concurrent.TimeUnit.SECONDS
                    )
                    .build()
                val enqueue = withContext(Dispatchers.IO) {
                    runCatching {
                        workManager.enqueueUniqueWork(
                            uniqueName,
                            androidx.work.ExistingWorkPolicy.REPLACE,
                            request
                        ).result.get()
                    }
                }
                if (enqueue.isFailure) {
                    dailyLogUploadState = "failed"
                    dailyLogUploadMessage = "Günlük log yüklemesi sıraya alınamadı."
                    dailyLogUploadProgress = null
                    return@launch
                }
                request.id
            }

            while (true) {
                val info = withContext(Dispatchers.IO) {
                    runCatching { workManager.getWorkInfoById(workId).get() }.getOrNull()
                }
                if (info == null) {
                    dailyLogUploadState = "failed"
                    dailyLogUploadMessage = "Arka plan yükleme durumu okunamadı."
                    dailyLogUploadProgress = null
                    break
                }
                val sent = info.progress.getInt("sent_chunks", 0)
                val total = info.progress.getInt("total_chunks", 0)
                if (total > 0) dailyLogUploadProgress = sent to total
                when (info.state) {
                    androidx.work.WorkInfo.State.SUCCEEDED -> {
                        if (applyVerifiedLogOutput(date, info.outputData)) {
                            diagnostics.record(
                                "daily_log_archive_verified", "INFO",
                                "Seçilen günlük log arşivi VM tarafından doğrulandı.",
                                details = JSONObject().put("uploadId", info.outputData.getString("upload_id"))
                                    .put("localDate", date)
                                    .put("acceptedEvents", info.outputData.getLong("accepted_events", 0))
                                    .put("compressedBytes", info.outputData.getLong("compressed_bytes", 0))
                                    .put("sha256", info.outputData.getString("sha256"))
                            )
                        } else {
                            dailyLogUploadState = "failed"
                            dailyLogUploadMessage = "VM doğrulama sonucu eksik."
                            dailyLogUploadProgress = null
                        }
                        break
                    }
                    androidx.work.WorkInfo.State.FAILED -> {
                        dailyLogUploadState = "failed"
                        dailyLogUploadMessage = info.outputData.getString("error")
                            ?: "VM günlük arşiv yüklemesini kabul etmedi."
                        dailyLogUploadProgress = null
                        diagnostics.record(
                            "daily_log_archive_upload_failed", "ERROR",
                            "Günlük log arşivinin parçalı yüklemesi başarısız oldu.",
                            details = JSONObject().put("localDate", date)
                        )
                        break
                    }
                    androidx.work.WorkInfo.State.CANCELLED -> {
                        dailyLogUploadState = "failed"
                        dailyLogUploadMessage = "Günlük arşiv yüklemesi iptal edildi."
                        dailyLogUploadProgress = null
                        break
                    }
                    androidx.work.WorkInfo.State.ENQUEUED,
                    androidx.work.WorkInfo.State.BLOCKED -> {
                        dailyLogUploadState = "uploading"
                        dailyLogUploadMessage = "Ağ bekleniyor / başarısız parçalar yeniden denenecek…"
                    }
                    androidx.work.WorkInfo.State.RUNNING -> {
                        dailyLogUploadState = "uploading"
                        dailyLogUploadMessage = if (total > 0) "Parça $sent/$total gönderiliyor…" else "Günlük arşiv hazırlanıyor…"
                    }
                }
                delay(750)
            }
        }
    }

    @Composable
    fun NewTicketCard() {
        Surface(
            color = TcPanel,
            shape = RoundedCornerShape(18.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, TcAccent.copy(alpha = .65f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("✎", color = TcAccent, fontSize = 22.sp)
                    Spacer(Modifier.width(9.dp))
                    Text("Yeni Ticket Oluştur", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = TcInk)
                }
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Açıklama (ne oldu? Sorun, hata veya istek...)") },
                    minLines = 3,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    textStyle = TextStyle(fontSize = 14.sp, color = TcInk),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = TcInk, unfocusedTextColor = TcInk,
                        focusedBorderColor = TcAccent, unfocusedBorderColor = TcStroke,
                        focusedLabelColor = TcAccent, unfocusedLabelColor = TcMuted,
                        cursorColor = TcAccent
                    )
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = {
                            ticketImagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                        enabled = !creatingTicket && selectedImages.size < 4,
                        modifier = Modifier.height(40.dp)
                    ) {
                        Text("RESİM EKLE", fontSize = 11.sp)
                    }
                    Spacer(Modifier.width(10.dp))
                    Text("En fazla 4 resim · ${selectedImages.size}/4", fontSize = 11.sp, color = TcMuted)
                }
                selectedImages.forEachIndexed { index, uri ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            ticketImageName(context, uri),
                            fontSize = 11.sp,
                            color = TcMuted,
                            modifier = Modifier.weight(1f),
                            maxLines = 1
                        )
                        TextButton(
                            onClick = { selectedImages = selectedImages.filterIndexed { i, _ -> i != index } },
                            enabled = !creatingTicket
                        ) { Text("KALDIR", fontSize = 10.sp, color = TcError) }
                    }
                }
                Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                    Text("Tanılama logları", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = TcInk)
                    Text(
                        "Uygulama ve bağlantı kayıtları ticket'a ayrıca eklenir.",
                        fontSize = 11.sp,
                        color = TcMuted,
                        modifier = Modifier.padding(top = 3.dp, bottom = 8.dp)
                    )
                    Surface(
                        color = TcPanel,
                        shape = RoundedCornerShape(13.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, TcStroke),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(11.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("▤", fontSize = 22.sp, color = TcMuted)
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text("Uygulama logları", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = TcInk)
                                    Text(
                                        "JSONL · GZIP · Otomatik hassas veri temizliği",
                                        fontSize = 10.sp,
                                        color = TcMuted
                                    )
                                }
                                val logReady = dailyLogDays.isNotEmpty()
                                Surface(
                                    color = if (logReady) TcGreen.copy(alpha = .12f) else TcSurfaceAlt,
                                    shape = RoundedCornerShape(20.dp)
                                ) {
                                    Text(
                                        when {
                                            dailyLogDaysLoading -> "Kontrol ediliyor"
                                            dailyLogDaysError != null -> "Hata"
                                            logReady -> "Hazır · ${dailyLogDays.size} gün"
                                            else -> "Hazır değil"
                                        },
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (logReady) TcGreen else TcMuted,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                                    )
                                }
                            }
                            OutlinedButton(
                                onClick = { dailyLogPickerExpanded = !dailyLogPickerExpanded },
                                enabled = dailyLogDays.isNotEmpty() && !dailyLogDaysLoading &&
                                    !creatingTicket && dailyLogUploadState != "uploading",
                                shape = RoundedCornerShape(24.dp),
                                modifier = Modifier.fillMaxWidth().height(40.dp).padding(top = 3.dp)
                            ) {
                                Text(
                                    if (dailyLogPickerExpanded) "Gün seçimini kapat" else "Logları Ekle",
                                    fontSize = 11.sp
                                )
                            }
                            if (dailyLogDaysLoading && dailyLogDays.isEmpty()) {
                                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 7.dp))
                            }
                            if (dailyLogDaysError != null) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(dailyLogDaysError!!, fontSize = 10.sp, color = TcError, modifier = Modifier.weight(1f))
                                    TextButton(onClick = { refreshDailyLogDays() }) {
                                        Text("YENİLE", fontSize = 10.sp)
                                    }
                                }
                            }
                            if (dailyLogDays.isEmpty() && !dailyLogDaysLoading && dailyLogDaysError == null) {
                                Text(
                                    "Henüz günlük kayıt bulunamadı. Loglar oluştuğunda buradan gün seçebilirsin.",
                                    fontSize = 10.sp,
                                    color = TcMuted,
                                    modifier = Modifier.padding(top = 6.dp)
                                )
                            }
                            if (dailyLogPickerExpanded) {
                                dailyLogDays.forEach { day ->
                                    val chosen = day.date == selectedLogDate
                                    Surface(
                                        color = if (chosen) TcAccent.copy(alpha = .08f) else TcSurfaceAlt.copy(alpha = .45f),
                                        shape = RoundedCornerShape(9.dp),
                                        border = androidx.compose.foundation.BorderStroke(
                                            1.dp, if (chosen) TcAccent else TcStroke
                                        ),
                                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
                                            .clickable(enabled = !creatingTicket && dailyLogUploadState != "uploading") {
                                                selectedLogDate = if (chosen) null else day.date
                                                dailyLogUploadState = "idle"
                                                dailyLogUploadMessage = null
                                                dailyLogUploadProgress = null
                                                verifiedLogUpload = null
                                            }
                                    ) {
                                        Row(
                                            Modifier.padding(horizontal = 9.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            RadioButton(
                                                selected = chosen,
                                                onClick = {
                                                    selectedLogDate = if (chosen) null else day.date
                                                    dailyLogUploadState = "idle"
                                                    dailyLogUploadMessage = null
                                                    dailyLogUploadProgress = null
                                                    verifiedLogUpload = null
                                                },
                                                enabled = !creatingTicket && dailyLogUploadState != "uploading",
                                                modifier = Modifier.size(28.dp)
                                            )
                                            Spacer(Modifier.width(6.dp))
                                            Column(Modifier.weight(1f)) {
                                                Text(day.date, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = TcInk)
                                                Text(
                                                    "${day.events} olay · ${day.errors} hata · ${day.warnings} uyarı",
                                                    fontSize = 10.sp,
                                                    color = TcMuted
                                                )
                                            }
                                            Text(formatLogBytes(day.bytes), fontSize = 10.sp, color = TcMuted)
                                        }
                                    }
                                }
                            }
                            if (selectedLogDate != null) {
                                val date = selectedLogDate!!
                                val selectedDay = dailyLogDays.firstOrNull { it.date == date }
                                Row(
                                    Modifier.fillMaxWidth().padding(top = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text("Seçili gün: $date", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = TcInk)
                                        Text(
                                            selectedDay?.let { "${formatLogBytes(it.bytes)} · ${it.events} olay" }
                                                ?: "Yerel arşiv yeniden kontrol edilecek",
                                            fontSize = 10.sp,
                                            color = TcMuted
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = { startDailyLogUpload(date) },
                                        enabled = !creatingTicket && dailyLogUploadState != "uploading" &&
                                            dailyLogUploadState != "verified",
                                        shape = RoundedCornerShape(22.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp)
                                    ) {
                                        if (dailyLogUploadState == "uploading") {
                                            CircularProgressIndicator(Modifier.size(13.dp), strokeWidth = 2.dp)
                                            Spacer(Modifier.width(5.dp))
                                        }
                                        Text(
                                            when (dailyLogUploadState) {
                                                "verified" -> "VM'de doğrulandı"
                                                "failed" -> "Yeniden dene"
                                                "uploading" -> "Yükleniyor"
                                                else -> "VM'ye yükle"
                                            },
                                            fontSize = 10.sp
                                        )
                                    }
                                }
                                val progress = dailyLogUploadProgress
                                if (progress != null && dailyLogUploadState == "uploading") {
                                    Text("Parça ${progress.first}/${progress.second}", fontSize = 10.sp, color = TcMuted)
                                    LinearProgressIndicator(
                                        progress = if (progress.second > 0) progress.first.toFloat() / progress.second else 0f,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                if (dailyLogUploadMessage != null) {
                                    Text(
                                        dailyLogUploadMessage!!,
                                        fontSize = 10.sp,
                                        color = when (dailyLogUploadState) {
                                            "verified" -> TcGreen
                                            "failed" -> TcError
                                            else -> TcMuted
                                        },
                                        modifier = Modifier.padding(top = 5.dp)
                                    )
                                }
                                if (dailyLogUploadState == "verified") {
                                    Text(
                                        "Bu log taslağa eklenecek. Taslak son gönderilene kadar Qoder başlamaz.",
                                        fontSize = 10.sp,
                                        color = TcGreen,
                                        modifier = Modifier.padding(top = 3.dp)
                                    )
                                }
                            }
                        }
                    }
                    Text(
                        "Log eklemek isteğe bağlıdır. Seçilen gün, VM doğrulaması tamamlanmadan taslağa eklenmez.",
                        fontSize = 10.sp,
                        color = TcMuted,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
                Button(
                    onClick = {
                        if (creatingTicket) return@Button
                        val note = description.trim()
                        creatingTicket = true
                        actionError = null
                        ticketSubmitMessage = null
                        diagnostics.record(
                            "ticket_create_tapped", "INFO", "Kullanıcı ticket gönder düğmesine bastı; loglar ayrı yüklenir.",
                            details = JSONObject().put("noteChars", note.length).put("includeLogs", false)
                        )
                        ticketScope.launch {

                            val selectedUpload = verifiedLogUpload?.takeIf {
                                selectedLogDate == null || it.localDate == selectedLogDate
                            }
                            if (selectedLogDate != null && selectedUpload == null) {
                                creatingTicket = false
                                actionError = "Önce seçili günün logunu VM'ye yükleyip doğrulayın."
                                return@launch
                            }
                            val callback = object : TicketApiClient.Callback<TicketDraft> {
                                override fun onSuccess(data: TicketDraft) {
                                    creatingTicket = false
                                    uploadProgress = null
                                    description = ""
                                    selectedImages = emptyList()
                                    selectedLogDate = null
                                    verifiedLogUpload = null
                                    dailyLogUploadState = "idle"
                                    dailyLogUploadMessage = null
                                    ticketSubmitMessage = "Taslak kaydedildi. Qoder henüz başlatılmadı."
                                    diagnostics.record("ticket_draft_saved", "INFO",
                                        "Ticket taslağı VM'de kaydedildi; worker kuyruğuna eklenmedi.",
                                        details = JSONObject().put("draftId", data.draft_id)
                                            .put("logUploadId", data.log_upload_id ?: JSONObject.NULL)
                                            .put("logVerified", data.log_verified)
                                            .put("imageCount", data.image_count))
                                    refreshDrafts()
                                }
                                override fun onFailure(error: TicketApiException) {
                                    creatingTicket = false
                                    uploadProgress = null
                                    actionError = error.message
                                    ticketSubmitMessage = null
                                    diagnostics.record("ticket_draft_save_failed", "ERROR",
                                        "Ticket taslağı kaydedilemedi.",
                                        details = JSONObject().put("httpCode", error.httpCode ?: JSONObject.NULL)
                                            .put("errorType", error.javaClass.simpleName)
                                            .put("errorMessage", error.message.take(180)))
                                }
                            }
                            val onProgress = { written: Long, total: Long ->
                                uploadProgress = if (total > 0) written.toFloat() / total else null
                            }
                            if (selectedImages.isEmpty()) {
                                client.createDraft(note, selectedUpload?.uploadId, callback, onProgress = onProgress)
                            } else {
                                val imageUris = selectedImages.toList()
                                val attachments: List<TicketApiClient.TicketAttachment> = try {
                                    withContext(Dispatchers.IO) {
                                        imageUris.map { prepareTicketImage(context, it) }
                                    }
                                } catch (error: Exception) {
                                    creatingTicket = false
                                    uploadProgress = null
                                    actionError = error.message ?: "Resimler hazırlanamadı."
                                    diagnostics.record(
                                        "ticket_images_prepare_failed", "ERROR", "Ticket görselleri hazırlanamadı.",
                                        details = WifiDiagnostics.exceptionDetails(error)
                                    )
                                    return@launch
                                }
                                diagnostics.record(
                                    "ticket_images_ready", "INFO", "Ticket görselleri yüklenecek şekilde hazırlandı.",
                                    details = JSONObject().put("imageCount", attachments.size)
                                        .put("totalImageBytes", attachments.sumOf { it.bytes.size })
                                )
                                client.createDraftWithImages(note, selectedUpload?.uploadId, attachments, callback, onProgress = onProgress)
                            }
                        }
                    },
                    enabled = description.isNotBlank() && !creatingTicket &&
                        (selectedLogDate == null || (dailyLogUploadState == "verified" &&
                            verifiedLogUpload?.localDate == selectedLogDate)),
                    colors = ButtonDefaults.buttonColors(containerColor = TcAccent, disabledContainerColor = TcSurfaceAlt),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.padding(top = 10.dp).fillMaxWidth().height(52.dp)
                ) {
                    if (creatingTicket) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
                        Spacer(Modifier.width(8.dp))
                        Text("GÖNDERİLİYOR…")
                    } else {
                        Text("TASLAĞI KAYDET", fontWeight = FontWeight.Bold)
                    }
                }
                if (selectedLogDate != null) {
                    val selectedUpload = verifiedLogUpload?.takeIf { it.localDate == selectedLogDate }
                    Text(
                        if (selectedUpload != null) "Ticket eki doğrulandı: ${selectedUpload.localDate} · ${selectedUpload.acceptedEvents} olay"
                        else "Seçilen gün doğrulanmadan taslak kaydedilemez.",
                        fontSize = 10.sp,
                        color = if (selectedUpload != null) TcGreen else TcMuted,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
                val currentUploadProgress = uploadProgress
                if (currentUploadProgress != null) {
                    val progress = currentUploadProgress.coerceIn(0f, 1f)
                    Surface(
                        color = TcSurfaceAlt,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text(
                                "Ticket sunucuya yükleniyor: %${(progress * 100).toInt()}",
                                fontSize = 12.sp,
                                color = TcInk
                            )
                            Spacer(Modifier.height(6.dp))
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth(),
                                color = TcAccent,
                                progress = progress
                            )
                        }
                    }
                }
                if (ticketSubmitMessage != null) {
                    Text(ticketSubmitMessage!!, fontSize = 12.sp, color = TcGreen, modifier = Modifier.padding(top = 8.dp))
                }
                if (actionError != null) {
                    Text(actionError!!, fontSize = 12.sp, color = TcError, modifier = Modifier.padding(top = 8.dp))
                }
            }
        }
    }

    fun submitSavedDraft(draft: TicketDraft) {
        if (processingDraftId != null) return
        processingDraftId = draft.draft_id
        actionError = null
        client.submitDraft(draft.draft_id, object : TicketApiClient.Callback<String> {
            override fun onSuccess(data: String) {
                processingDraftId = null
                ticketSubmitMessage = "Ticket kuyruğa gönderildi."
                diagnostics.record("ticket_draft_submitted", "INFO",
                    "Kullanıcı taslağı son gönderimle worker kuyruğuna aldı.",
                    details = JSONObject().put("draftId", draft.draft_id).put("ticketId", data))
                refreshDrafts()
                refreshLists()
            }
            override fun onFailure(error: TicketApiException) {
                processingDraftId = null
                actionError = error.message
            }
        })
    }

    fun discardSavedDraft(draft: TicketDraft) {
        if (processingDraftId != null) return
        processingDraftId = draft.draft_id
        client.discardDraft(draft.draft_id, object : TicketApiClient.Callback<Unit> {
            override fun onSuccess(data: Unit) {
                processingDraftId = null
                diagnostics.record("ticket_draft_discarded", "INFO", "Ticket taslağı silindi.",
                    details = JSONObject().put("draftId", draft.draft_id))
                refreshDrafts()
            }
            override fun onFailure(error: TicketApiException) {
                processingDraftId = null
                actionError = error.message
            }
        })
    }

    fun doReply() {
        val uuid = detail?.ticket?.ticket_id ?: return
        val note = replyNote.trim().takeIf { it.isNotBlank() } ?: "Tiket yeniden başlatıldı."
        replying = true
        client.reply(uuid, note, callback = object : TicketApiClient.Callback<Unit> {
            override fun onSuccess(data: Unit) {
                replying = false
                replyNote = ""
                refreshDetail()
            }
            override fun onFailure(error: TicketApiException) {
                replying = false
                actionError = error.message
            }
        })
    }

    fun doCancel() {
        val uuid = detail?.ticket?.ticket_id ?: return
        client.cancel(uuid, callback = object : TicketApiClient.Callback<Unit> {
            override fun onSuccess(data: Unit) {
                detail = null
                screen = TcScreen.LIST
                refreshLists()
            }
            override fun onFailure(error: TicketApiException) {
                actionError = error.message
            }
        })
    }

    @Composable
    fun SavedDraftsSection() {
        TicketSection("Kaydedilen taslaklar (${savedDrafts.size})") {
            if (savedDrafts.isEmpty()) {
                Text(
                    if (draftsLoading) "Taslaklar yükleniyor…" else "Kaydedilmiş taslak yok.",
                    fontSize = 11.sp,
                    color = TcMuted
                )
            } else {
                savedDrafts.forEach { draft ->
                    Surface(
                        color = TcPanel,
                        shape = RoundedCornerShape(12.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, TcStroke),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 7.dp)
                    ) {
                        Column(Modifier.padding(11.dp)) {
                            Text(draft.title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = TcInk, maxLines = 2)
                            Text(draft.note, fontSize = 11.sp, color = TcMuted, maxLines = 3,
                                modifier = Modifier.padding(top = 3.dp))
                            val logText = when {
                                draft.log_upload_id == null -> "Log eklenmedi"
                                draft.log_verified -> "${draft.log_local_date ?: "Günlük log"} · ${draft.log_event_count} olay · SHA-256 doğrulandı"
                                else -> "Log doğrulaması eksik"
                            }
                            Text(
                                "$logText · ${draft.image_count} resim",
                                fontSize = 10.sp,
                                color = if (draft.log_upload_id != null && !draft.log_verified) TcError else TcMuted,
                                modifier = Modifier.padding(top = 5.dp)
                            )
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(
                                    onClick = { discardSavedDraft(draft) },
                                    enabled = processingDraftId == null
                                ) { Text("SİL", fontSize = 10.sp, color = TcError) }
                                Spacer(Modifier.width(5.dp))
                                Button(
                                    onClick = { submitSavedDraft(draft) },
                                    enabled = processingDraftId == null &&
                                        (draft.log_upload_id == null || draft.log_verified),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp)
                                ) {
                                    if (processingDraftId == draft.draft_id) {
                                        CircularProgressIndicator(Modifier.size(13.dp), strokeWidth = 2.dp, color = Color.White)
                                    } else Text("SON GÖNDER", fontSize = 10.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }


    @Composable
    fun ListScreen() {
        val activeCount = activePage?.items?.count { TicketStatus.isActive(it.status) } ?: 0
        val resolvedCount = historyPage?.items?.count { it.status == TicketStatus.RESOLVED } ?: 0
        val unansweredCount = historyPage?.items?.count { it.status == TicketStatus.UNANSWERED || it.status == TicketStatus.FAILED } ?: 0
        val connected = TicketDeviceKeys.isRegistered(context)

        Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("AI Hata Çözüm Merkezi", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = TcInk)
                    Text("VM yapay zekâ destekli çözüm sistemi", fontSize = 10.sp, color = TcMuted)
                }
                Text("⚙", fontSize = 24.sp, color = TcMuted)
            }
            Spacer(Modifier.height(10.dp))
            Surface(
                color = TcPanel,
                shape = RoundedCornerShape(14.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, if (connected) TcGreen.copy(alpha = .55f) else TcError.copy(alpha = .6f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(horizontal = 10.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("●", color = if (connected) TcGreen else TcError, fontSize = 16.sp)
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(if (connected) "Cihaz oturumu aktif" else "Cihaz oturumu kapalı", color = TcInk, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Text("VM: hattrick-vm · Güvenli oturum", color = TcMuted, fontSize = 10.sp)
                    }
                    TextButton(onClick = {
                        client.logoutAi(object : TicketApiClient.Callback<Unit> {
                            override fun onSuccess(data: Unit) {
                                connectionError = null
                                aiPassword = ""
                                screen = TcScreen.ENROLLMENT
                            }
                            override fun onFailure(error: TicketApiException) {
                                TicketDeviceKeys.clearAccessToken(context)
                                connectionError = "Yerel oturum kapatıldı. Sunucu oturumu yenilenirken hata oluştu: " + error.message
                                screen = TcScreen.ENROLLMENT
                            }
                        })
                    }) { Text("Bağlantıyı kes", fontSize = 9.sp, color = TcAccent) }
                }
            }
            Spacer(Modifier.height(8.dp))
            Surface(
                color = TcPanel,
                shape = RoundedCornerShape(14.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, TcStroke),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Qoder / Model durumu", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = TcInk)
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            onClick = { refreshRuntimeStatus() },
                            enabled = !runtimeLoading,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        ) {
                            if (runtimeLoading) {
                                CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp)
                            } else {
                                Text("YENİLE", fontSize = 9.sp)
                            }
                        }
                    }
                    Text(
                        "Worker: " + when (runtimeWorkerEnabled) {
                            true -> "Çalışıyor"
                            false -> "Kapalı"
                            null -> "Bilinmiyor"
                        } + "  ·  AI Gateway: " + when (runtimeGatewayConfigured) {
                            true -> "Ayarlı"
                            false -> "Ayarlı değil"
                            null -> "Bilinmiyor"
                        },
                        fontSize = 10.sp, color = TcMuted
                    )
                    Text(
                        "Qoder API: $qoderLastResult",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = when {
                            qoderLastResult.contains("yanıtı alındı", true) -> TcGreen
                            qoderLastResult.contains("hata", true) -> TcError
                            else -> TcMuted
                        }
                    )
                    Text(
                        "CLI: $qoderCliVersion  ·  Sağlayıcı: $qoderProvider",
                        fontSize = 9.sp, color = TcMuted
                    )
                    Text("Model: $qoderModel", fontSize = 9.sp, color = TcMuted)
                    qoderLastResultAt?.let {
                        Text("Son Qoder olayı: " + it.replace("T", " ").take(19), fontSize = 9.sp, color = TcMuted)
                    }
                    runtimeError?.let {
                        Text("Durum alınamadı: $it", fontSize = 9.sp, color = TcError, maxLines = 2)
                    }
                    Text(
                        "API sonucu son gerçek Qoder çalıştırmasından okunur; AI Gateway ayarı, sağlayıcı API anahtarıyla aynı değildir.",
                        fontSize = 8.sp, color = TcMuted
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CountChip("Aktif", activeCount, TcBlue, Modifier.weight(1f)) {
                    ticketListCategory = TicketListCategory.ACTIVE
                    screen = TcScreen.TICKET_LIST
                }
                CountChip("Çözüldü", resolvedCount, TcGreen, Modifier.weight(1f)) {
                    ticketListCategory = TicketListCategory.RESOLVED
                    screen = TcScreen.TICKET_LIST
                }
                CountChip("Cevapsız", unansweredCount, TcError, Modifier.weight(1f)) {
                    ticketListCategory = TicketListCategory.UNANSWERED
                    screen = TcScreen.TICKET_LIST
                }
            }
            Spacer(Modifier.height(16.dp))
            NewTicketCard()
            Spacer(Modifier.height(12.dp))
            SavedDraftsSection()
            Spacer(Modifier.height(18.dp))
            TicketSection("Aktif Ticketler ($activeCount)") {
                val items = activePage?.items?.filter { TicketStatus.isActive(it.status) } ?: emptyList()
                if (items.isEmpty()) Text("Aktif ticket yok", fontSize = 12.sp, color = TcMuted)
                else items.forEach { ticket -> TicketRow(ticket) { openTicket(ticket) } }
            }
            Spacer(Modifier.height(10.dp))
            TicketSection("Geçmiş Ticketler (${historyPage?.items?.size ?: 0})") {
                val items = historyPage?.items ?: emptyList()
                if (items.isEmpty()) Text("Geçmiş ticket yok", fontSize = 12.sp, color = TcMuted)
                else items.forEach { ticket -> TicketRow(ticket) { openTicket(ticket) } }
            }
            if (listError != null) {
                Text(listError!!, color = TcError, fontSize = 12.sp)
                Button(onClick = { refreshLists() }) { Text("YENİDEN DENE") }
            }
            if (loadingLists && activePage == null && historyPage == null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp), color = TcAccent)
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }

    @Composable
    fun TicketListScreen(category: TicketListCategory) {
        val items = when (category) {
            TicketListCategory.ACTIVE ->
                activePage?.items?.filter { TicketStatus.isActive(it.status) } ?: emptyList()
            TicketListCategory.RESOLVED ->
                historyPage?.items?.filter { it.status == TicketStatus.RESOLVED } ?: emptyList()
            TicketListCategory.UNANSWERED ->
                historyPage?.items?.filter {
                    it.status == TicketStatus.UNANSWERED || it.status == TicketStatus.FAILED
                } ?: emptyList()
        }
        val title = when (category) {
            TicketListCategory.ACTIVE -> "Aktif Ticketler (${items.size})"
            TicketListCategory.RESOLVED -> "Çözülen Ticketler (${items.size})"
            TicketListCategory.UNANSWERED -> "Cevapsız Ticketler (${items.size})"
        }

        Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("‹", fontSize = 28.sp, color = TcBlue, modifier = Modifier.clickable {
                    ticketListCategory = null
                    screen = TcScreen.LIST
                })
                Spacer(Modifier.width(10.dp))
                Text(title, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = TcInk, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(16.dp))
            if (items.isEmpty()) {
                Text("Bu kategoride ticket yok", fontSize = 12.sp, color = TcMuted)
            } else {
                items.forEach { ticket -> TicketRow(ticket) { openTicket(ticket) } }
            }
        }
    }

    @Composable
    fun DetailScreen() {
        val currentDetail = detail ?: return
        val ticket = currentDetail.ticket
        val attempts = currentDetail.attempts
        val artifacts = currentDetail.artifacts
        val steps = currentDetail.workflow.ifEmpty {
            listOf(
                TicketWorkflowStage("code", "Kod güncellendi", "pending", "Sunucu kanıtı bekleniyor.", null, null),
                TicketWorkflowStage("build", "Build tamamlandı", "pending", "CI build kanıtı bekleniyor.", null, null),
                TicketWorkflowStage("signed", "İmzalandı", "pending", "APK imza doğrulaması bekleniyor.", null, null),
                TicketWorkflowStage("published", "Yayınlandı", "pending", "GitHub Release kanıtı bekleniyor.", null, null)
            )
        }

        Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("‹", fontSize = 28.sp, color = TcBlue, modifier = Modifier.clickable { detail = null; screen = TcScreen.LIST })
                Spacer(Modifier.width(10.dp))
                Text("Ticket Detayı", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = TcInk, modifier = Modifier.weight(1f))
                Text("⋮", fontSize = 24.sp, color = TcMuted)
            }
            Spacer(Modifier.height(12.dp))
            Surface(color = TcPanel, shape = RoundedCornerShape(18.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, TcStroke), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text(ticket.title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = TcInk)
                    Text("Ticket: ${ticket.ticket_id}", fontSize = 10.sp, color = TcMuted, modifier = Modifier.padding(top = 5.dp))
                    Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        StatusChip(ticket.status)
                        Spacer(Modifier.width(10.dp))
                        Text("Uygulama: ${ticket.app_version ?: "-"}", fontSize = 12.sp, color = TcMuted)
                        Spacer(Modifier.weight(1f))
                        if (TicketStatus.isActive(ticket.status) && ticket.status != TicketStatus.NEEDS_USER) {
                            TextButton(onClick = { doCancel() }, enabled = !detailLoading) {
                                Text("İPTAL ET", fontSize = 10.sp, color = TcError)
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f)) {
                            Text("Oluşturma", fontSize = 10.sp, color = TcMuted)
                            Text(ticket.created_at ?: "-", fontSize = 11.sp, color = TcInk)
                        }
                        Column(Modifier.weight(1f)) {
                            Text("Güncelleme", fontSize = 10.sp, color = TcMuted)
                            Text(ticket.updated_at ?: "-", fontSize = 11.sp, color = TcInk)
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Surface(color = TcPanel, shape = RoundedCornerShape(18.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, TcStroke), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Text("İşlem Akışı", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = TcInk)
                    Spacer(Modifier.height(12.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        steps.forEachIndexed { index, step ->
                            val verified = step.status == "verified"
                            val failed = step.status == "failed" || step.status == "blocked"
                            val running = step.status == "running"
                            val stageColor = when {
                                verified -> TcGreen
                                failed -> TcError
                                running -> TcBlue
                                else -> TcMuted
                            }
                            val stageBackground = when {
                                verified -> TcGreen.copy(alpha = .2f)
                                failed -> TcError.copy(alpha = .12f)
                                running -> TcBlue.copy(alpha = .12f)
                                else -> TcSurfaceAlt
                            }
                            Column(Modifier.weight(1f).clip(RoundedCornerShape(10.dp))
                                .clickable { selectedWorkflowStage = step }
                                .padding(vertical = 3.dp, horizontal = 2.dp),
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                Box(Modifier.size(30.dp).clip(RoundedCornerShape(50))
                                    .background(stageBackground)
                                    .border(1.dp, if (verified || failed || running) stageColor else TcStroke, RoundedCornerShape(50)),
                                    contentAlignment = Alignment.Center) {
                                    Text(
                                        when {
                                            verified -> "✓"
                                            failed -> "!"
                                            else -> (index + 1).toString()
                                        },
                                        color = stageColor, fontSize = 13.sp, fontWeight = FontWeight.Bold
                                    )
                                }
                                Spacer(Modifier.height(5.dp))
                                Text(step.label, fontSize = 9.sp, color = stageColor,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center, maxLines = 2)
                            }
                        }
                    }
                    steps.filter { it.status == "failed" || it.status == "blocked" }.forEach { stage ->
                        Text(
                            stage.label + ": " + (stage.message ?: "Aşama tamamlanamadı."),
                            fontSize = 10.sp, color = TcError, modifier = Modifier.padding(top = 5.dp)
                        )
                    }
                    Text("Ayrıntı ve kanıt için aşamaya dokun. Yeşil tik yalnızca sunucunun doğruladığı gerçek commit, CI build, APK imzası ve Release kanıtıyla verilir.",
                        fontSize = 10.sp, color = TcMuted, modifier = Modifier.padding(top = 8.dp))
                }
            }
            selectedWorkflowStage?.let { stage ->
                val evidenceText = stage.evidence?.entries
                    ?.joinToString("\n") { (key, value) -> "$key: $value" }
                    ?.take(4000)
                    .orEmpty()
                AlertDialog(
                    onDismissRequest = { selectedWorkflowStage = null },
                    title = { Text(stage.label, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
                    text = {
                        Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                            Text("Durum: ${stage.status}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            stage.message?.takeIf { it.isNotBlank() }?.let {
                                Text(it, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
                            }
                            stage.updated_at?.let {
                                Text("Güncelleme: $it", fontSize = 10.sp, color = TcMuted, modifier = Modifier.padding(top = 6.dp))
                            }
                            Text("Kanıt", fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 10.dp))
                            Text(evidenceText.ifBlank { "Bu aşama için henüz doğrulanmış kanıt yok." },
                                fontSize = 10.sp, color = TcMuted, modifier = Modifier.padding(top = 4.dp))
                        }
                    },
                    confirmButton = { TextButton(onClick = { selectedWorkflowStage = null }) { Text("KAPAT") } }
                )
            }
            Spacer(Modifier.height(12.dp))
            Surface(color = TcPanel, shape = RoundedCornerShape(18.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, TcStroke), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Text("Mesajlar", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = TcInk)
                    Spacer(Modifier.height(8.dp))
                    val messages = currentDetail.messages.takeLast(8)
                    if (messages.isEmpty()) Text("Henüz mesaj yok", fontSize = 12.sp, color = TcMuted)
                    else messages.forEach { msg ->
                        val isAgent = msg.sender.contains("agent", true) || msg.sender.contains("qoder", true)
                        Surface(color = if (isAgent) Color(0xFFEAF3FD) else TcSurfaceAlt,
                            shape = RoundedCornerShape(14.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, if (isAgent) TcAccent.copy(alpha = .35f) else TcStroke),
                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                            Column(Modifier.padding(12.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("${msg.sender}${msg.kind?.let { " ($it)" } ?: ""}", fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold, color = TcInk)
                                    Text(msg.created_at ?: "-", fontSize = 9.sp, color = TcMuted)
                                }
                                Text(msg.body, fontSize = 12.sp, color = TcInk, modifier = Modifier.padding(top = 6.dp))
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Surface(color = TcPanel, shape = RoundedCornerShape(18.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, TcStroke), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Text("Teknik Bilgiler", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = TcInk)
                    Spacer(Modifier.height(8.dp))
                    attempts.forEach { a ->
                        Text("Deneme ${a.attempt_number} • ${TicketStatus.label(a.status)}", fontSize = 12.sp, color = TcInk, fontWeight = FontWeight.SemiBold)
                        Text("Dal: ${a.branch ?: "-"}   Commit: ${a.commit_sha?.take(12) ?: "-"}", fontSize = 10.sp, color = TcMuted)
                        if (!a.result.isNullOrBlank()) Text(a.result, fontSize = 11.sp, color = TcMuted)
                        Spacer(Modifier.height(7.dp))
                    }
                    artifacts.forEach { art ->
                        Text(art.kind, fontSize = 12.sp, color = TcInk, fontWeight = FontWeight.SemiBold)
                        if (!art.url.isNullOrBlank()) Text(art.url, fontSize = 10.sp, color = TcBlue)
                        if (!art.commit_sha.isNullOrBlank()) Text("Commit: ${art.commit_sha}", fontSize = 10.sp, color = TcMuted)
                        if (!art.apk_sha256.isNullOrBlank()) Text("APK SHA-256: ${art.apk_sha256}", fontSize = 10.sp, color = TcMuted)
                        (art.metadata ?: emptyMap()).forEach { (k, v) -> Text("$k: $v", fontSize = 10.sp, color = TcMuted) }
                        Spacer(Modifier.height(6.dp))
                    }
                    if (attempts.isEmpty() && artifacts.isEmpty()) Text("Henüz build veya yayın kaydı yok.", fontSize = 12.sp, color = TcMuted)
                }
            }
            Spacer(Modifier.height(12.dp))
            Surface(color = TcPanel, shape = RoundedCornerShape(18.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, TcStroke), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Text("Olay Zaman Çizelgesi", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = TcInk)
                    val events = (ticketEvents?.items ?: emptyList()).takeLast(12)
                    if (events.isEmpty()) Text("Olay yok", fontSize = 12.sp, color = TcMuted)
                    else events.forEach { ev ->
                        val type = ev.optString("type", ev.optString("event", "olay"))
                        val body = ev.optString("message", ev.optString("body", ""))
                        Text("• $type", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = TcInk,
                            modifier = Modifier.padding(top = 8.dp))
                        if (body.isNotBlank()) Text(body, fontSize = 11.sp, color = TcMuted)
                        Text(ev.optString("created_at", ev.optString("timestamp", "-")), fontSize = 9.sp, color = TcMuted)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            if (ticket.status == TicketStatus.NEEDS_USER || ticket.status == TicketStatus.FAILED || ticket.status == TicketStatus.UNANSWERED) {
                OutlinedTextField(
                    value = replyNote, onValueChange = { replyNote = it },
                    modifier = Modifier.fillMaxWidth(), label = { Text("Yeni mesaj") }, minLines = 2, maxLines = 4,
                    colors = OutlinedTextFieldDefaults.colors(focusedTextColor = TcInk, unfocusedTextColor = TcInk,
                        focusedBorderColor = TcAccent, unfocusedBorderColor = TcStroke,
                        focusedLabelColor = TcAccent, unfocusedLabelColor = TcMuted)
                )
                Button(onClick = { doReply() }, enabled = !replying,
                    colors = ButtonDefaults.buttonColors(containerColor = TcAccent),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    if (replying) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
                    else Text(if (ticket.status == TicketStatus.NEEDS_USER) "YANITI GÖNDER" else "TEKRAR BAŞLAT")
                }
            }
            if (actionError != null) Text(actionError!!, color = TcError, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            if (detailLoading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = TcAccent)
            Spacer(Modifier.height(24.dp))
        }
    }

    CompositionLocalProvider(
        LocalTextStyle provides MaterialTheme.typography.bodyMedium.copy(
            fontFamily = FontFamily.Default,
            color = TcInk
        )
    ) {
      Column(modifier = modifier.fillMaxSize().background(TcBg)) {
        when (screen) {
            TcScreen.ENROLLMENT -> EnrollmentScreen()
            TcScreen.LIST -> ListScreen()
            TcScreen.DETAIL -> DetailScreen()
            TcScreen.TICKET_LIST -> ticketListCategory?.let { TicketListScreen(it) } ?: ListScreen()
        }
      }
    }
}
