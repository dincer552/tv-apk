package com.dincer552.tvremote

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.result.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.GetContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject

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

private val TcInk = Color(0xFF252525)
private val TcMuted = Color(0xFF666666)
private val TcSurface = Color.White
private val TcAccent = Color(0xFF087CF0)
private val TcError = Color(0xFFB3261E)

private enum class TcScreen { ENROLLMENT, LIST, DETAIL }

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
    val client = remember(context, diagnostics, tvHost, savedTokenPresent) {
        TicketApiClient(context, onTrace = { event, level, message, details ->
            diagnostics.record(
                event, level, message,
                host = tvHost.takeIf { it.isNotBlank() },
                tokenPresent = savedTokenPresent,
                details = details
            )
        })
    }
    DisposableEffect(client) { onDispose { client.close() } }

    val prefs = context.getSharedPreferences(TICKET_CACHE_PREFS, Context.MODE_PRIVATE)

    var connecting by remember { mutableStateOf(false) }
    var aiPassword by remember { mutableStateOf("") }
    var connectionError by remember { mutableStateOf<String?>(null) }
    var activePage by remember { mutableStateOf<TicketPage?>(null) }
    var historyPage by remember { mutableStateOf<TicketPage?>(null) }
    var loadingLists by remember { mutableStateOf(false) }
    var listError by remember { mutableStateOf<String?>(null) }
    var detail by remember { mutableStateOf<TicketDetail?>(null) }
    var detailLoading by remember { mutableStateOf(false) }
    var ticketEvents by remember { mutableStateOf<TicketEvents?>(null) }
    var replyNote by remember { mutableStateOf("") }
    var replying by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var cancellingTicketId by remember { mutableStateOf<String?>(null) }

    var description by remember { mutableStateOf("") }
    var attachments by remember { mutableStateOf<List<TicketApiClient.TicketAttachment>>(emptyList()) }
    var pickerError by remember { mutableStateOf<String?>(null) }

    val activity = context as ComponentActivity
    val pickImage = rememberLauncherForActivityResult(GetContent()) { uri ->
        pickerError = null
        uri?.let {
            val resolver = context.contentResolver
            val contentType = resolver.getType(it) ?: mimeForExtension(it.lastPathSegment ?: "")
            val fileName = it.lastPathSegment?.takeIf { it.isNotBlank() } ?: "gorsel"
            runCatching {
                resolver.openInputStream(it)?.use { input ->
                    input.buffered().readBytes()
                }
            }.onSuccess { bytes ->
                if (bytes.isEmpty()) pickerError = "Görsel boş."
                else if (bytes.size > 2 * 1024 * 1024) pickerError = "Görsel çok büyük (maksimum 2 MiB)."
                else if (attachments.size >= 4) pickerError = "En fazla 4 görsel eklenebilir."
                else attachments = attachments + listOf(TicketApiClient.TicketAttachment(fileName, contentType, bytes))
            }.onFailure { pickerError = "Görsel okunamadı: ${it.message ?: it.javaClass.simpleName}" }
        }
    }

    fun mimeForExtension(path: String): String = when (val ext = path.substringAfterLast('.').lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        else -> "application/octet-stream"
    }

    var description by remember { mutableStateOf("") }
    var includeLogs by remember { mutableStateOf(true) }
    var creatingTicket by remember { mutableStateOf(false) }
    var ticketSubmitMessage by remember { mutableStateOf<String?>(null) }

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
                kotlinx.coroutines.delay(15000)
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

    LaunchedEffect(screen) {
        if (screen == TcScreen.LIST) refreshLists()
    }

    @Composable
    fun EnrollmentScreen() {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(modifier = Modifier.fillMaxWidth()) {
                Text("AI Hata Çözüm Merkezi", style = MaterialTheme.typography.titleLarge, color = TcInk)
                Spacer(Modifier.weight(1f))
                Text("v$appVersion", fontSize = 12.sp, color = TcMuted)
            }
            Spacer(Modifier.height(8.dp))
            Text("VM yapay zekâ bağlantısı", color = TcMuted, fontSize = 14.sp)
            Spacer(Modifier.height(22.dp))
            Surface(
                color = TcSurface,
                shape = RoundedCornerShape(14.dp),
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
                        textStyle = TextStyle(fontSize = 14.sp)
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
                        modifier = Modifier.fillMaxWidth().padding(top = 16.dp)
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
    fun CountChip(label: String, count: Int, color: Color) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(modifier = Modifier.size(6.dp).clip(RoundedCornerShape(3.dp)).background(color))
            Spacer(Modifier.width(4.dp))
            Text("$label $count", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = color)
        }
    }

    @Composable
    fun StatusChip(status: String) {
        val color = Color(TicketStatus.color(status))
        Box(modifier = Modifier.padding(end = 8.dp).clip(RoundedCornerShape(6.dp)).background(color)) {
            Text(TicketStatus.label(status), fontSize = 10.sp, color = Color.White,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
        }
    }

    @Composable
    fun TicketSection(title: String, content: @Composable () -> Unit) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(title, fontSize = 12.sp, color = TcMuted, modifier = Modifier.padding(bottom = 6.dp))
            content()
            Divider(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
        }
    }

    @Composable
    fun TicketRow(ticket: Ticket, onClick: () -> Unit) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(ticket.title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = TcInk)
                Text("Son güncelleme: ${ticket.updated_at ?: ticket.created_at ?: "-"}",
                    fontSize = 11.sp, color = TcMuted)
            }
            Column(horizontalAlignment = Alignment.End) {
                StatusChip(ticket.status)
                if (TicketStatus.isActive(ticket.status) && ticket.status != TicketStatus.NEEDS_USER) {
                    TextButton(onClick = {
                        if (cancellingTicketId == null) {
                            cancellingTicketId = ticket.ticket_id
                            client.cancel(ticket.ticket_id, callback = object : TicketApiClient.Callback<Unit> {
                                override fun onSuccess(data: Unit) { cancellingTicketId = null; refreshLists() }
                                override fun onFailure(error: TicketApiException) { cancellingTicketId = null; actionError = error.message }
                            })
                        }
                    }, enabled = cancellingTicketId != ticket.ticket_id) {
                        if (cancellingTicketId == ticket.ticket_id) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        else Text("İPTAL ET", fontSize = 10.sp, color = TcError)
                    }
                }
            }
        }
        Divider(modifier = Modifier.fillMaxWidth())
    }

    @Composable
    fun NewTicketCard() {
        Surface(color = TcSurface, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().padding(8.dp)) {
            Column(Modifier.padding(16.dp)) {
                Text("Yeni tiket oluştur", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = TcInk)
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Açıklama (ne oldu?)") },
                    minLines = 4,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    textStyle = TextStyle(fontSize = 13.sp)
                )
                Row(modifier = Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = includeLogs, onCheckedChange = { includeLogs = it })
                    Text("Wi-Fi tanılama loglarını ekle", fontSize = 13.sp, modifier = Modifier.padding(start = 8.dp))
                }
                Row(modifier = Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = { pickImage.launch("image/*") },
                        enabled = !creatingTicket && attachments.size < 4,
                        modifier = Modifier.padding(top = 4.dp)
                    ) {
                        Text("RESİM EKLE (${attachments.size}/4)", fontSize = 12.sp)
                    }
                    if (attachments.isNotEmpty()) {
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = { attachments = emptyList() }, modifier = Modifier.padding(top = 4.dp)) {
                            Text("EKLERİ TEMİZLE", fontSize = 10.sp)
                        }
                    }
                }
                if (attachments.isNotEmpty()) {
                    Row(modifier = Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        attachments.forEachIndexed { index, att ->
                            Column {
                                val bitmap = remember(att) {
                                    runCatching {
                                        BitmapFactory.decodeByteArray(att.bytes, 0, att.bytes.size)
                                    }.getOrNull()?.asImageBitmap()
                                }
                                bitmap?.let {
                                    Image(imageBitmap = it, contentDescription = att.fileName,
                                        modifier = Modifier.size(44.dp).clip(RoundedCornerShape(6.dp)))
                                }
                                Text(att.fileName, fontSize = 9.sp, color = TcMuted, maxLines = 1,
                                    modifier = Modifier.width(52.dp))
                                TextButton(onClick = { attachments = attachments.filterIndexed { i, _ -> i != index } }) {
                                    Text("Kaldır", fontSize = 9.sp)
                                }
                            }
                        }
                    }
                }
                if (pickerError != null) {
                    Text(pickerError!!, color = TcError, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
                }
                Button(
                    onClick = {
                        if (creatingTicket) return@Button
                        val note = description.trim()
                        creatingTicket = true
                        actionError = null
                        ticketSubmitMessage = null
                        diagnostics.record(
                            "ticket_create_tapped", "INFO", "Kullanıcı LOG + NOTU GÖNDER düğmesine bastı.",
                            details = JSONObject()
                                .put("noteChars", note.length)
                                .put("includeLogs", includeLogs)
                        )
                        val snapshot = runCatching {
                            if (includeLogs) diagnostics.exportJson(tvHost, savedTokenPresent, savedTokenRejected) else null
                        }.getOrElse { error ->
                            creatingTicket = false
                            actionError = "Tanılama kaydı hazırlanamadı: " + (error.message ?: error.javaClass.simpleName)
                            diagnostics.record(
                                "ticket_snapshot_failed", "ERROR", "Tiket için tanılama kaydı hazırlanamadı.",
                                details = WifiDiagnostics.exceptionDetails(error)
                            )
                            null
                        }
                        if (includeLogs && snapshot == null) {
                            creatingTicket = false
                        } else {
                            diagnostics.record(
                                "ticket_snapshot_ready", "INFO", "Tiket tanılama kaydı hazırlandı.",
                                details = JSONObject()
                                    .put("included", snapshot != null)
                                    .put("snapshotBytes", snapshot?.toByteArray(Charsets.UTF_8)?.size ?: 0)
                            )
                            val createCallback = object : TicketApiClient.Callback<String> {
                                override fun onSuccess(data: String) {
                                    creatingTicket = false
                                    description = ""
                                    attachments = emptyList()
                                    ticketSubmitMessage = "Tiket oluşturuldu ve VM kuyruğuna alındı."
                                    diagnostics.record(
                                        "ticket_create_accepted", "INFO", "Sunucu tiket kaydını kabul etti ve kuyruğa aldı.",
                                        details = JSONObject().put("ticketId", data)
                                    )
                                    refreshLists()
                                }
                                override fun onFailure(error: TicketApiException) {
                                    creatingTicket = false
                                    actionError = error.message
                                    ticketSubmitMessage = null
                                    diagnostics.record(
                                        "ticket_create_failed", "ERROR", "Tiket oluşturma işlemi başarısız oldu.",
                                        details = JSONObject()
                                            .put("httpCode", error.httpCode ?: JSONObject.NULL)
                                            .put("errorType", error.javaClass.simpleName)
                                            .put("errorMessage", error.message.take(180))
                                    )
                                }
                            }
                            if (attachments.isNotEmpty()) {
                                client.createTicketWithImages(note, snapshot ?: null, attachments, createCallback)
                            } else {
                                client.createTicket(note, snapshot ?: null, createCallback)
                            }
                        }
                    },
                    enabled = description.isNotBlank() && !creatingTicket,
                    modifier = Modifier.padding(top = 12.dp).fillMaxWidth()
                ) {
                    if (creatingTicket) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
                        Spacer(Modifier.width(8.dp))
                        Text("GÖNDERİLİYOR…")
                    } else {
                        Text("LOG + NOTU GÖNDER")
                    }
                }
                if (ticketSubmitMessage != null) {
                    Text(ticketSubmitMessage!!, fontSize = 11.sp, color = Color(0xFF16824A),
                        modifier = Modifier.padding(top = 8.dp))
                }
                if (actionError != null) {
                    Text(actionError!!, fontSize = 11.sp, color = TcError,
                        modifier = Modifier.padding(top = 8.dp))
                }
            }
        }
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
    fun ListScreen() {
        val activeCount = activePage?.items?.count { TicketStatus.isActive(it.status) } ?: 0
        val resolvedCount = historyPage?.items?.count { it.status == TicketStatus.RESOLVED } ?: 0
        val unansweredCount = historyPage?.items?.count { it.status == TicketStatus.UNANSWERED || it.status == TicketStatus.FAILED } ?: 0

        Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            Row(modifier = Modifier.fillMaxWidth()) {
                Text("‹", style = MaterialTheme.typography.titleLarge, color = TcAccent,
                    modifier = Modifier.clickable(onClick = onBack))
                Spacer(Modifier.width(8.dp))
                Text("AI Hata Çözüm Merkezi", style = MaterialTheme.typography.titleLarge, color = TcInk)
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = {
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
                    }
                ) { Text("AI BAĞLANTISINI KES", fontSize = 8.sp, color = TcError) }
                Text("v$appVersion", fontSize = 12.sp, color = TcMuted)
            }
            Spacer(Modifier.height(12.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                CountChip("Aktif", activeCount, TcAccent)
                CountChip("Çözüldü", resolvedCount, Color(0xFF20A879))
                CountChip("Cevapsız", unansweredCount, Color(0xFFB3261E))
            }
            Spacer(Modifier.height(16.dp))
            NewTicketCard()
            Spacer(Modifier.height(16.dp))
            TicketSection("Aktif tiketler ($activeCount)") {
                val items = activePage?.items?.filter { TicketStatus.isActive(it.status) } ?: emptyList()
                if (items.isEmpty()) Text("Aktif tiket yok", fontSize = 12.sp, color = TcMuted)
                else items.forEach { ticket -> TicketRow(ticket) { openTicket(ticket) } }
            }
            TicketSection("Geçmiş tiketler (${historyPage?.items?.size ?: 0})") {
                val items = historyPage?.items ?: emptyList()
                if (items.isEmpty()) Text("Geçmiş tiket yok", fontSize = 12.sp, color = TcMuted)
                else items.forEach { ticket -> TicketRow(ticket) { openTicket(ticket) } }
            }
            if (listError != null) {
                Text(listError!!, color = TcError, fontSize = 12.sp)
                Button(onClick = { refreshLists() }) { Text("YENİDEN DENE") }
            }
            if (actionError != null) {
                Text(actionError!!, color = TcError, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            }
            if (loadingLists && activePage == null && historyPage == null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(Modifier.height(24.dp))
                }
            }
        }
    }

    @Composable
    fun DetailScreen() {
        val currentDetail = detail ?: return
        val ticket = currentDetail.ticket

        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp).verticalScroll(rememberScrollState())
        ) {
            Row(modifier = Modifier.fillMaxWidth()) {
                Text("‹", style = MaterialTheme.typography.titleLarge, color = TcAccent,
                    modifier = Modifier.clickable(onClick = { detail = null; screen = TcScreen.LIST }))
                Spacer(Modifier.width(8.dp))
                Text(ticket.title, style = MaterialTheme.typography.titleLarge, color = TcInk)
            }
            Text("Tiket ${ticket.ticket_id}", fontSize = 12.sp, color = TcMuted)
            if (TicketStatus.isActive(ticket.status) && ticket.status != TicketStatus.NEEDS_USER) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { doCancel() }, enabled = !detailLoading) { Text("İPTAL ET", color = TcError) }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                StatusChip(ticket.status)
                Text("Uygulama: ${ticket.app_version ?: "-"}", fontSize = 12.sp, color = TcMuted)
            }
            Spacer(Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("Oluşturma: ${ticket.created_at ?: "-"}", fontSize = 11.sp, color = TcMuted)
                Text("Güncelleme: ${ticket.updated_at ?: "-"}", fontSize = 11.sp, color = TcMuted)
            }
            Spacer(Modifier.height(16.dp))

            TicketDetailSection("Qoder mesajları ve yanıtları") {
                val messages = currentDetail.messages.takeLast(4)
                if (messages.isEmpty()) Text("Mesaj yok", fontSize = 12.sp, color = TcMuted)
                else messages.forEach { msg ->
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically) {
                            Text("${msg.sender}${msg.kind?.let { " ($it)" } ?: ""}",
                                fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = TcInk)
                            Text(msg.created_at ?: "-", fontSize = 10.sp, color = TcMuted)
                        }
                        Text(msg.body, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                        Divider(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
                    }
                }
            }

            TicketDetailSection("Deneme geçmişi") {
                val attempts = currentDetail.attempts
                if (attempts.isEmpty()) Text("Deneme yok", fontSize = 12.sp, color = TcMuted)
                else attempts.forEach { a ->
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically) {
                            Text("Deneme ${a.attempt_number} ${a.worker?.let { "($it)" } ?: ""}", fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold, color = TcInk)
                            Text(TicketStatus.label(a.status), fontSize = 10.sp, color = Color(TicketStatus.color(a.status)))
                        }
                        val times = buildString { append(a.started_at ?: "-"); append(" → "); append(a.ended_at ?: "-") }
                        Text(times, fontSize = 11.sp, color = TcMuted)
                        if (!a.result.isNullOrBlank()) Text("Sonuç: ${a.result}", fontSize = 12.sp)
                        val ids = buildString {
                            if (!a.branch.isNullOrBlank()) append("Dal: ${a.branch} ")
                            if (!a.commit_sha.isNullOrBlank()) append("Commit: ${a.commit_sha.take(12)}")
                        }
                        if (ids.isNotBlank()) Text(ids.trim(), fontSize = 11.sp, color = TcMuted)
                        Divider(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
                    }
                }
            }

            TicketDetailSection("Ekinler ve yayın bilgisi") {
                val artifacts = currentDetail.artifacts
                if (artifacts.isEmpty()) Text("Ekin yok", fontSize = 12.sp, color = TcMuted)
                else artifacts.forEach { art ->
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (art.kind == "image") {
                            val meta = art.metadata ?: emptyMap()
                            val imageId = meta["image_id"]?.toString().takeIf { it.isNotBlank() } ?: return@forEach
                            val fileName = meta["filename"]?.toString().takeIf { it.isNotBlank() } ?: "görsel"
                            val sizeBytes = (meta["size_bytes"] as? Int) ?: 0
                            var imageBitmap by remember(imageId) { mutableStateOf<ImageBitmap?>(null) }
                            var imageLoading by remember(imageId) { mutableStateOf(false) }
                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("Görsel", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = TcInk)
                                Spacer(Modifier.weight(1f))
                                Button(
                                    onClick = {
                                        if (imageBitmap == null && !imageLoading) {
                                            imageLoading = true
                                            client.ticketImage(ticket.ticket_id, imageId,
                                                object : TicketApiClient.Callback<ByteArray> {
                                                    override fun onSuccess(data: ByteArray) {
                                                        imageLoading = false
                                                        imageBitmap = runCatching {
                                                            BitmapFactory.decodeByteArray(data, 0, data.size)
                                                        }.getOrNull()?.asImageBitmap()
                                                    }
                                                    override fun onFailure(error: TicketApiException) {
                                                        imageLoading = false
                                                        actionError = error.message
                                                    }
                                                })
                                        }
                                    },
                                    enabled = !imageLoading
                                ) {
                                    if (imageLoading) {
                                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                    } else {
                                        Text(if (imageBitmap == null) "GÖRÜNTÜLE" else "GÖRÜNTÜLE")
                                    }
                                }
                            }
                            Text("$fileName · ${(sizeBytes / 1024.0).roundToInt()} KiB", fontSize = 11.sp, color = TcMuted)
                            imageBitmap?.let {
                                Image(imageBitmap = it, contentDescription = fileName,
                                    modifier = Modifier.size(140.dp).clip(RoundedCornerShape(8.dp))
                                        .padding(top = 6.dp))
                            }
                        } else {
                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(art.kind, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = TcInk)
                                if (!art.url.isNullOrBlank()) Text(art.url, fontSize = 11.sp, color = TcMuted)
                            }
                            val ids = buildString {
                                if (!art.commit_sha.isNullOrBlank()) append("commit: ${art.commit_sha.take(12)}  ")
                                if (!art.apk_sha256.isNullOrBlank()) append("apk-sha256: ${art.apk_sha256.take(16)}")
                            }
                            if (ids.isNotBlank()) Text(ids.trim(), fontSize = 11.sp, color = TcMuted)
                            (art.metadata ?: emptyMap()).forEach { (k, v) ->
                                Text("$k: $v", fontSize = 11.sp, color = TcMuted)
                            }
                        }
                        Divider(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
                    }
                }
            }

            TicketDetailSection("Olay zaman çizelgesi") {
                val events = (ticketEvents?.items ?: emptyList()).takeLast(4)
                if (events.isEmpty()) Text("Olay yok", fontSize = 12.sp, color = TcMuted)
                else events.forEach { ev ->
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically) {
                            val type = ev.optString("type", ev.optString("event", "olay"))
                            Text(type, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = TcInk)
                            Text(ev.optString("created_at", ev.optString("timestamp", "-")),
                                fontSize = 10.sp, color = TcMuted)
                        }
                        val body = ev.optString("message", ev.optString("body", ""))
                        if (body.isNotBlank()) Text(body, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                        Divider(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            when {
                ticket.status == TicketStatus.NEEDS_USER ||
                    ticket.status == TicketStatus.FAILED ||
                    ticket.status == TicketStatus.UNANSWERED -> {
                    Row(modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = replyNote,
                            onValueChange = { replyNote = it },
                            modifier = Modifier.weight(1f),
                            label = { Text("Yeni mesaj") },
                            minLines = 2,
                            maxLines = 4
                        )
                        Button(onClick = { doReply() }, enabled = !replying) {
                            if (replying) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            else Text(if (ticket.status == TicketStatus.NEEDS_USER) "YANITI GÖNDER" else "TEKRAR BAŞLAT")
                        }
                    }
                }
            }
            if (actionError != null) {
                Text(actionError!!, color = TcError, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            }
            if (detailLoading) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(Modifier.height(24.dp))
                }
            }
        }
    }

    Column(modifier = modifier) {
        when (screen) {
            TcScreen.ENROLLMENT -> EnrollmentScreen()
            TcScreen.LIST -> ListScreen()
            TcScreen.DETAIL -> DetailScreen()
        }
    }
}
