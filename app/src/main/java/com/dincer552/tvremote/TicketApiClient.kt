package com.dincer552.tvremote

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ForwardingSink
import okio.buffer
import java.io.ByteArrayOutputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit

const val TICKET_API_BASE_URL = "https://tickets.dinceryuksek.com"
class TicketApiException(override val message: String, val httpCode: Int? = null, cause: Throwable? = null) : Exception(message, cause)
private data class TicketHttpResponse(val code: Int, val message: String, val body: String, val raw: ByteArray)
data class DeviceApprovalLink(
    val requestId: String,
    val approvalUrl: String,
    val expiresAt: String?
)

data class AiGatewaySession(
    val accessToken: String,
    val expiresAt: String,
    val expiresInSeconds: Long
)

data class TicketServerHealth(
    val ok: Boolean,
    val workerEnabled: Boolean,
    val aiGatewayConfigured: Boolean
)

data class VerifiedLogUpload(
    val uploadId: String,
    val localDate: String,
    val compressedBytes: Long,
    val uncompressedBytes: Long,
    val acceptedEvents: Long,
    val sha256: String
)

class TicketApiClient(
    private val context: Context,
    private val onTrace: (String, String, String, org.json.JSONObject) -> Unit = { _, _, _, _ -> },
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS).build(),
    private val executor: java.util.concurrent.ExecutorService = Executors.newSingleThreadExecutor(),
    private val mainHandler: Handler = Handler(Looper.getMainLooper())
) {
    interface Callback<T> {
        fun onSuccess(data: T)
        fun onFailure(error: TicketApiException)
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val closeStarted = AtomicBoolean(false)

    private fun trace(event: String, level: String, message: String, details: org.json.JSONObject = org.json.JSONObject()) {
        runCatching { onTrace(event, level, message, details) }
    }

    fun appVersion(): String = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
    }.getOrDefault("1.0.0")

    fun close() {
        if (!closeStarted.compareAndSet(false, true)) return
        executor.shutdownNow()
        Thread({
            runCatching { client.dispatcher.cancelAll() }
            runCatching { client.dispatcher.executorService.shutdown() }
            runCatching { client.connectionPool.evictAll() }
        }, "ticket-api-cleanup").apply {
            isDaemon = true
            start()
        }
    }

    fun serverHealth(callback: Callback<TicketServerHealth>) {
        call(
            "GET", "/v1/health", ByteArray(0), signed = false,
            onResponse = { response ->
                if (response.code != 200) {
                    callback.onFailure(httpError(response))
                } else {
                    val json = runCatching { org.json.JSONObject(response.body) }.getOrNull()
                    if (json == null) {
                        callback.onFailure(TicketApiException("VM sağlık yanıtı çözümlenemedi.", response.code))
                    } else {
                        callback.onSuccess(
                            TicketServerHealth(
                                ok = json.optBoolean("ok", false),
                                workerEnabled = json.optBoolean("worker_enabled", false),
                                aiGatewayConfigured = json.optBoolean("ai_gateway_configured", false)
                            )
                        )
                    }
                }
            },
            onFailure = callback::onFailure
        )
    }

    fun authenticateAi(password: String, callback: Callback<AiGatewaySession>) {
        val body = org.json.JSONObject()
            .put("password", password)
            .put("device_id", TicketDeviceKeys.deviceId(context))
            .put("label", "TV Kumanda · " + android.os.Build.MODEL)
            .put("public_key_pem", TicketDeviceKeys.publicKeyPem(context))
            .toString().toByteArray(Charsets.UTF_8)
        call(
            "POST", "/v1/ai/auth", body, signed = false,
            onResponse = { response ->
                if (response.code != 200) {
                    callback.onFailure(httpError(response))
                } else {
                    val json = runCatching { org.json.JSONObject(response.body) }.getOrNull()
                    val token = json?.optString("access_token")?.takeIf { it.length in 40..200 }
                    val expires = json?.optString("expires_at")?.takeIf { it.isNotBlank() }
                    if (token == null || expires == null) {
                        callback.onFailure(TicketApiException("VM geçerli AI oturumu döndürmedi.", response.code))
                    } else {
                        callback.onSuccess(AiGatewaySession(token, expires, json.optLong("expires_in", 0)))
                    }
                }
            },
            onFailure = callback::onFailure
        )
    }

    fun logoutAi(callback: Callback<Unit>) {
        call("POST", "/v1/ai/logout", "{}".toByteArray(Charsets.UTF_8),
            onResponse = { response ->
                if (response.code == 200) {
                    TicketDeviceKeys.clearAccessToken(context)
                    callback.onSuccess(Unit)
                } else callback.onFailure(httpError(response))
            },
            onFailure = callback::onFailure
        )
    }

    fun createDeviceLink(
        label: String,
        publicKeyPem: String,
        pollSecret: String,
        callback: Callback<DeviceApprovalLink>
    ) {
        val body = org.json.JSONObject()
            .put("device_id", TicketDeviceKeys.deviceId(context))
            .put("label", label)
            .put("public_key_pem", publicKeyPem)
            .put("poll_secret", pollSecret)
            .toString().toByteArray(Charsets.UTF_8)
        call("POST", "/v1/device-links", body, signed = false,
            onResponse = { response ->
                if (response.code != 201) {
                    callback.onFailure(httpError(response))
                } else {
                    val json = runCatching { org.json.JSONObject(response.body) }.getOrNull()
                    val requestId = json?.optString("request_id")?.takeIf { it.isNotBlank() }
                    val approvalUrl = json?.optString("approval_url")?.takeIf { it.startsWith("https://tickets.dinceryuksek.com/") }
                    if (requestId == null || approvalUrl == null) {
                        callback.onFailure(TicketApiException("Sunucu geçerli bir cihaz onay bağlantısı döndürmedi.", response.code))
                    } else {
                        callback.onSuccess(DeviceApprovalLink(requestId, approvalUrl, json.optString("expires_at").takeIf { it.isNotBlank() }))
                    }
                }
            },
            onFailure = callback::onFailure
        )
    }

    fun deviceLinkStatus(
        requestId: String,
        pollSecret: String,
        callback: Callback<String>
    ) {
        call(
            "GET",
            "/v1/device-links/$requestId/status",
            ByteArray(0),
            extraHeaders = mapOf("X-Device-Link-Secret" to pollSecret),
            signed = false,
            onResponse = { response ->
                if (response.code != 200) {
                    callback.onFailure(httpError(response))
                } else {
                    val status = runCatching {
                        org.json.JSONObject(response.body).optString("status")
                    }.getOrDefault("")
                    if (status in setOf("pending", "approved", "rejected", "expired")) {
                        callback.onSuccess(status)
                    } else {
                        callback.onFailure(TicketApiException("Cihaz eşleştirme durumu çözümlenemedi.", response.code))
                    }
                }
            },
            onFailure = callback::onFailure
        )
    }

    fun createTicket(
        note: String,
        logSnapshot: String?,
        callback: Callback<String>,
        onProgress: ((written: Long, total: Long) -> Unit)? = null
    ) {
        val device = org.json.JSONObject()
            .put("manufacturer", android.os.Build.MANUFACTURER)
            .put("model", android.os.Build.MODEL)
            .put("android_version", android.os.Build.VERSION.RELEASE)
        val root = org.json.JSONObject().put("note", note).put("app_version", appVersion()).put("device", device)
        if (logSnapshot != null) root.put("log_snapshot", logSnapshot)
        val body = root.toString().toByteArray(Charsets.UTF_8)
        trace("ticket_payload_prepared", "INFO", "Tiket gönderim paketi hazırlandı.",
            org.json.JSONObject()
                .put("noteChars", note.length)
                .put("logIncluded", logSnapshot != null)
                .put("logSnapshotBytes", logSnapshot?.toByteArray(Charsets.UTF_8)?.size ?: 0)
                .put("payloadBytes", body.size)
                .put("appVersion", appVersion()))
        call("POST", "/v1/tickets", body,
            extraHeaders = mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
            onProgress = onProgress,
            onResponse = { response ->
                when (response.code) {
                    200, 201, 202 -> {
                        val json = runCatching { org.json.JSONObject(response.body) }.getOrNull()
                        val id = json?.optJSONObject("ticket")?.optString("ticket_id")?.takeIf { it.isNotBlank() }
                            ?: json?.optString("ticket_id")?.takeIf { it.isNotBlank() }
                            ?: json?.optString("id")?.takeIf { it.isNotBlank() }
                        if (id != null) callback.onSuccess(id)
                        else callback.onFailure(TicketApiException("Sunucu tiket kimliğini döndürmedi.", response.code))
                    }
                    else -> callback.onFailure(httpError(response))
                }
            },
            onFailure = callback::onFailure
        )
    }

    /**
     * Compresses one selected local day as a streaming GZIP JSONL archive and
     * transfers it in resumable, device-signed 256 KiB chunks. A failed upload
     * keeps its deterministic local staging file; retrying the same date and
     * content resumes the server session using the archive SHA-256 as key.
     */
    fun uploadDailyLogArchive(
        diagnostics: WifiDiagnostics,
        date: String,
        callback: Callback<VerifiedLogUpload>,
        onProgress: ((sentChunks: Int, totalChunks: Int) -> Unit)? = null
    ) {
        try {
            executor.execute {
                val result = runCatching {
                    require(Regex("\\d{4}-\\d{2}-\\d{2}").matches(date)) { "Günlük log tarihi geçersiz." }
                    if (!diagnostics.flushDailyLogs(15_000)) throw TicketApiException("Günlük log yazma kuyruğu tamamlanamadı.")

                    val stagingDir = File(context.filesDir, "log-upload-staging").apply {
                        if (!exists() && !mkdirs()) throw TicketApiException("Log yükleme alanı oluşturulamadı.")
                    }
                    stagingDir.listFiles().orEmpty().filter {
                        it.isFile && (it.name.endsWith(".jsonl.gz") || it.name.endsWith(".tmp")) &&
                            System.currentTimeMillis() - it.lastModified() > TimeUnit.HOURS.toMillis(24)
                    }.forEach { it.delete() }
                    var temporary: File? = null
                    try {
                        // Keep a failed snapshot in app-private storage so a process restart
                        // resumes the exact same manifest even if more logs arrive that day.
                        val existingArchive = stagingDir.listFiles().orEmpty()
                            .filter { it.isFile && it.name.startsWith("$date-") && it.name.endsWith(".jsonl.gz") }
                            .maxByOrNull { it.lastModified() }
                        var uncompressedBytes = 0L
                        val archive: File
                        val sha256: String
                        if (existingArchive != null) {
                            archive = existingArchive
                            val expectedHash = archive.name.removePrefix("$date-").removeSuffix(".jsonl.gz")
                            val actualDigest = MessageDigest.getInstance("SHA-256")
                            FileInputStream(archive).use { input ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    actualDigest.update(buffer, 0, count)
                                }
                            }
                            sha256 = actualDigest.digest().joinToString("") { "%02x".format(it) }
                            if (expectedHash != sha256) throw TicketApiException("Bekleyen yerel arşivin SHA-256 değeri uyuşmuyor.")
                            GZIPInputStream(FileInputStream(archive)).use { input ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    uncompressedBytes += count
                                    if (uncompressedBytes > 10L * 1024 * 1024) throw TicketApiException("Bekleyen arşiv 10 MB sınırını aşıyor.")
                                }
                            }
                        } else {
                            val generated = File.createTempFile("$date-", ".tmp", stagingDir)
                            temporary = generated
                            val digest = MessageDigest.getInstance("SHA-256")
                            var eventCount = 0
                            FileOutputStream(generated).use { fileOutput ->
                                val digestOutput = DigestOutputStream(BufferedOutputStream(fileOutput, 64 * 1024), digest)
                                GZIPOutputStream(digestOutput, 64 * 1024).use { gzip ->
                                    diagnostics.readLogDay(date).forEach { line ->
                                        val bytes = line.toByteArray(Charsets.UTF_8)
                                        uncompressedBytes += bytes.size + 1L
                                        if (uncompressedBytes > 10L * 1024 * 1024) {
                                            throw TicketApiException("Seçilen günlük arşiv 10 MB sınırını aşıyor.")
                                        }
                                        gzip.write(bytes)
                                        gzip.write('\n'.code)
                                        eventCount++
                                    }
                                }
                            }
                            if (eventCount == 0) throw TicketApiException("Seçilen tarihte gönderilecek log olayı yok.")
                            sha256 = digest.digest().joinToString("") { "%02x".format(it) }
                            archive = File(stagingDir, "$date-$sha256.jsonl.gz")
                            if (archive.exists() && !archive.delete()) throw TicketApiException("Önceki geçici arşiv yenilenemedi.")
                            if (!generated.renameTo(archive)) throw TicketApiException("Sıkıştırılmış log arşivi kaydedilemedi.")
                        }

                        val compressedBytes = archive.length()
                        if (compressedBytes !in 1..(11L * 1024 * 1024)) {
                            throw TicketApiException("Sıkıştırılmış günlük arşiv 11 MB sınırını aşıyor.")
                        }
                        val chunkSize = 256 * 1024
                        val chunkCount = ((compressedBytes + chunkSize - 1) / chunkSize).toInt()
                        val manifest = org.json.JSONObject()
                            .put("upload_key", sha256)
                            .put("local_date", date)
                            .put("compressed_size", compressedBytes)
                            .put("uncompressed_size", uncompressedBytes)
                            .put("chunk_size", chunkSize)
                            .put("chunk_count", chunkCount)
                            .put("sha256", sha256)
                        val started = executeSignedUploadRequest(
                            "POST", "/v1/log-uploads", manifest.toString().toByteArray(Charsets.UTF_8),
                            "application/json; charset=utf-8", mapOf("Idempotency-Key" to sha256)
                        )
                        if (started.code !in 200..299) throw httpError(started)
                        val startJson = org.json.JSONObject(started.body)
                        val uploadId = startJson.optString("upload_id").takeIf { it.isNotBlank() }
                            ?: throw TicketApiException("VM yükleme oturum kimliğini döndürmedi.", started.code)

                        val statusResponse = executeSignedUploadRequest("GET", "/v1/log-uploads/$uploadId", ByteArray(0))
                        if (statusResponse.code != 200) throw httpError(statusResponse)
                        val statusJson = org.json.JSONObject(statusResponse.body)
                        val missingArray = statusJson.optJSONArray("missing_chunks")
                            ?: throw TicketApiException("VM eksik parça listesini döndürmedi.", statusResponse.code)
                        val missing = (0 until missingArray.length()).map { missingArray.getInt(it) }.toSet()
                        val total = chunkCount
                        var sent = total - missing.size
                        mainHandler.post { onProgress?.invoke(sent, total) }

                        FileInputStream(archive).use { input ->
                            for (index in 0 until total) {
                                val expected = minOf(chunkSize.toLong(), compressedBytes - index.toLong() * chunkSize).toInt()
                                val block = ByteArray(expected)
                                var offset = 0
                                while (offset < expected) {
                                    val read = input.read(block, offset, expected - offset)
                                    if (read < 0) throw TicketApiException("Yerel arşiv beklenenden önce bitti.")
                                    offset += read
                                }
                                if (index !in missing) continue
                                val chunkHash = MessageDigest.getInstance("SHA-256").digest(block)
                                    .joinToString("") { "%02x".format(it) }
                                var lastError: TicketApiException? = null
                                for (attempt in 0 until 3) {
                                    try {
                                        val response = executeSignedUploadRequest(
                                            "POST", "/v1/log-uploads/$uploadId/chunks/$index", block,
                                            "application/octet-stream",
                                            mapOf("X-Chunk-SHA256" to chunkHash, "Idempotency-Key" to "$sha256-$index")
                                        )
                                        if (response.code !in 200..299) {
                                            val apiError = httpError(response)
                                            if (response.code in 400..499 && response.code != 429) throw apiError
                                            lastError = apiError
                                        } else {
                                            lastError = null
                                            break
                                        }
                                    } catch (error: TicketApiException) {
                                        lastError = error
                                        if (error.httpCode in 400..499 && error.httpCode != 429) throw error
                                    }
                                    if (attempt < 2) Thread.sleep(500L * (attempt + 1))
                                }
                                if (lastError != null) throw lastError
                                sent++
                                mainHandler.post { onProgress?.invoke(sent, total) }
                            }
                        }

                        val completed = executeSignedUploadRequest(
                            "POST", "/v1/log-uploads/$uploadId/complete", "{}".toByteArray(Charsets.UTF_8)
                        )
                        if (completed.code !in 200..299) throw httpError(completed)
                        val verified = org.json.JSONObject(completed.body)
                        if (!verified.optBoolean("verified", false) || verified.optString("sha256") != sha256) {
                            throw TicketApiException("VM arşiv hash doğrulamasını onaylamadı.", completed.code)
                        }
                        archive.delete()
                        VerifiedLogUpload(
                            uploadId = uploadId,
                            localDate = date,
                            compressedBytes = compressedBytes,
                            uncompressedBytes = uncompressedBytes,
                            acceptedEvents = verified.optLong("accepted_events", 0),
                            sha256 = sha256
                        )
                    } finally {
                        temporary?.delete()
                    }
                }
                mainHandler.post {
                    result.fold(callback::onSuccess, { error ->
                        callback.onFailure(error as? TicketApiException
                            ?: TicketApiException(error.message ?: "Günlük log yüklemesi başarısız.", cause = error))
                    })
                }
            }
        } catch (error: Exception) {
            mainHandler.post { callback.onFailure(TicketApiException(error.message ?: "Yükleme başlatılamadı.", cause = error)) }
        }
    }

    /** Executes a signed request synchronously; call only from this client's IO executor. */
    private fun executeSignedUploadRequest(
        method: String,
        path: String,
        body: ByteArray,
        contentType: String = "application/json; charset=utf-8",
        extraHeaders: Map<String, String> = emptyMap()
    ): TicketHttpResponse {
        val deviceId = TicketDeviceKeys.registeredDeviceId(context)
            ?: throw TicketApiException("AI bağlantısı etkin değil. AI erişim parolanızla bağlanın.")
        val accessToken = TicketDeviceKeys.accessToken(context)
            ?: throw TicketApiException("AI oturumu bulunamadı. Yeniden bağlanın.")
        val builder = Request.Builder().url("$TICKET_API_BASE_URL$path").header("Accept", "application/json")
        val requestBody = if (method == "GET") null else body.toRequestBody(contentType.toMediaType())
        builder.method(method, requestBody)
        if (method != "GET") builder.header("Content-Type", contentType)
        builder.header("Authorization", "Bearer $accessToken")
        TicketSigner.headers(context, deviceId, method, path, body).forEach { (name, value) -> builder.header(name, value) }
        extraHeaders.forEach { (name, value) -> builder.header(name, value) }
        return try {
            client.newCall(builder.build()).execute().use { response ->
                val raw = response.body?.bytes() ?: ByteArray(0)
                val copy = TicketHttpResponse(response.code, response.message, raw.toString(Charsets.UTF_8), raw)
                if (copy.code == 401 || copy.code == 403) TicketDeviceKeys.markUnregistered(context)
                copy
            }
        } catch (error: Exception) {
            if (error is TicketApiException) throw error
            throw networkError(error)
        }
    }

    data class TicketAttachment(val fileName: String, val contentType: String, val bytes: ByteArray)

    fun createTicketWithImages(
        note: String,
        logSnapshot: String?,
        attachments: List<TicketAttachment>,
        callback: Callback<String>,
        onProgress: ((written: Long, total: Long) -> Unit)? = null
    ) {
        require(attachments.isNotEmpty())
        val device = org.json.JSONObject()
            .put("manufacturer", android.os.Build.MANUFACTURER)
            .put("model", android.os.Build.MODEL)
            .put("android_version", android.os.Build.VERSION.RELEASE)
        val boundary = "TvRemote-${UUID.randomUUID()}"
        val out = ByteArrayOutputStream()
        fun part(name: String, value: String) {
            out.write(("--$boundary\r\n").toByteArray(Charsets.US_ASCII))
            out.write(("Content-Disposition: form-data; name=\"$name\"\r\n\r\n").toByteArray(Charsets.US_ASCII))
            out.write(value.toByteArray(Charsets.UTF_8))
            out.write("\r\n".toByteArray(Charsets.US_ASCII))
        }
        part("note", note)
        part("app_version", appVersion())
        part("device", device.toString())
        logSnapshot?.takeIf { it.isNotBlank() }?.let { part("log_snapshot", it) }
        for (att in attachments) {
            out.write(("--$boundary\r\n").toByteArray(Charsets.US_ASCII))
            out.write(("Content-Disposition: form-data; name=\"image[]\"; filename=\"${att.fileName}\"\r\n").toByteArray(Charsets.US_ASCII))
            out.write(("Content-Type: ${att.contentType}\r\n\r\n").toByteArray(Charsets.US_ASCII))
            out.write(att.bytes)
            out.write("\r\n".toByteArray(Charsets.US_ASCII))
        }
        out.write(("--$boundary--\r\n").toByteArray(Charsets.US_ASCII))
        val body = out.toByteArray()
        val contentType = "multipart/form-data; boundary=$boundary"
        trace("ticket_images_prepared", "INFO", "Tiket + resim gönderim paketi hazırlandı.",
            org.json.JSONObject()
                .put("noteChars", note.length)
                .put("logIncluded", logSnapshot != null)
                .put("imageCount", attachments.size)
                .put("payloadBytes", body.size)
                .put("appVersion", appVersion()))
        call("POST", "/v1/tickets", body, contentType = contentType,
            extraHeaders = mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
            onProgress = onProgress,
            onResponse = { response ->
                when (response.code) {
                    200, 201, 202 -> {
                        val json = runCatching { org.json.JSONObject(response.body) }.getOrNull()
                        val id = json?.optJSONObject("ticket")?.optString("ticket_id")?.takeIf { it.isNotBlank() }
                            ?: json?.optString("ticket_id")?.takeIf { it.isNotBlank() }
                            ?: json?.optString("id")?.takeIf { it.isNotBlank() }
                        if (id != null) callback.onSuccess(id)
                        else callback.onFailure(TicketApiException("Sunucu tiket kimliğini döndürmedi.", response.code))
                    }
                    else -> callback.onFailure(httpError(response))
                }
            },
            onFailure = callback::onFailure
        )
    }

    fun createDraft(
        note: String,
        logUploadId: String?,
        callback: Callback<TicketDraft>,
        onProgress: ((written: Long, total: Long) -> Unit)? = null
    ) {
        val device = org.json.JSONObject()
            .put("manufacturer", android.os.Build.MANUFACTURER)
            .put("model", android.os.Build.MODEL)
            .put("android_version", android.os.Build.VERSION.RELEASE)
        val root = org.json.JSONObject()
            .put("note", note)
            .put("app_version", appVersion())
            .put("device", device)
        logUploadId?.takeIf { it.isNotBlank() }?.let { root.put("log_upload_id", it) }
        call(
            "POST", "/v1/tickets/drafts", root.toString().toByteArray(Charsets.UTF_8),
            extraHeaders = mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
            onProgress = onProgress,
            onResponse = { response ->
                if (response.code !in setOf(200, 201)) {
                    callback.onFailure(httpError(response))
                } else {
                    val draft = runCatching {
                        org.json.JSONObject(response.body).getJSONObject("draft").toTicketDraft()
                    }.getOrNull()
                    if (draft == null || draft.draft_id.isBlank()) {
                        callback.onFailure(TicketApiException("VM taslak kimliğini döndürmedi.", response.code))
                    } else callback.onSuccess(draft)
                }
            },
            onFailure = callback::onFailure
        )
    }

    fun createDraftWithImages(
        note: String,
        logUploadId: String?,
        attachments: List<TicketAttachment>,
        callback: Callback<TicketDraft>,
        onProgress: ((written: Long, total: Long) -> Unit)? = null
    ) {
        require(attachments.size in 1..4)
        val device = org.json.JSONObject()
            .put("manufacturer", android.os.Build.MANUFACTURER)
            .put("model", android.os.Build.MODEL)
            .put("android_version", android.os.Build.VERSION.RELEASE)
        val boundary = "TvRemoteDraft-${UUID.randomUUID()}"
        val out = ByteArrayOutputStream()
        fun part(name: String, value: String) {
            out.write(("--$boundary\r\n").toByteArray(Charsets.US_ASCII))
            out.write(("Content-Disposition: form-data; name=\"$name\"\r\n\r\n").toByteArray(Charsets.US_ASCII))
            out.write(value.toByteArray(Charsets.UTF_8))
            out.write("\r\n".toByteArray(Charsets.US_ASCII))
        }
        part("note", note)
        part("app_version", appVersion())
        part("device", device.toString())
        logUploadId?.takeIf { it.isNotBlank() }?.let { part("log_upload_id", it) }
        for (attachment in attachments) {
            out.write(("--$boundary\r\n").toByteArray(Charsets.US_ASCII))
            out.write(("Content-Disposition: form-data; name=\"image[]\"; filename=\"${attachment.fileName}\"\r\n").toByteArray(Charsets.US_ASCII))
            out.write(("Content-Type: ${attachment.contentType}\r\n\r\n").toByteArray(Charsets.US_ASCII))
            out.write(attachment.bytes)
            out.write("\r\n".toByteArray(Charsets.US_ASCII))
        }
        out.write(("--$boundary--\r\n").toByteArray(Charsets.US_ASCII))
        call(
            "POST", "/v1/tickets/drafts", out.toByteArray(),
            contentType = "multipart/form-data; boundary=$boundary",
            extraHeaders = mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
            onProgress = onProgress,
            onResponse = { response ->
                if (response.code !in setOf(200, 201)) {
                    callback.onFailure(httpError(response))
                } else {
                    val draft = runCatching {
                        org.json.JSONObject(response.body).getJSONObject("draft").toTicketDraft()
                    }.getOrNull()
                    if (draft == null || draft.draft_id.isBlank()) {
                        callback.onFailure(TicketApiException("VM taslak kimliğini döndürmedi.", response.code))
                    } else callback.onSuccess(draft)
                }
            },
            onFailure = callback::onFailure
        )
    }

    fun drafts(callback: Callback<List<TicketDraft>>) {
        call(
            "GET", "/v1/tickets/drafts", ByteArray(0),
            onResponse = { response ->
                if (response.code != 200) callback.onFailure(httpError(response))
                else {
                    val result = runCatching {
                        val items = org.json.JSONObject(response.body).optJSONArray("items") ?: org.json.JSONArray()
                        (0 until items.length()).mapNotNull { items.optJSONObject(it)?.toTicketDraft() }
                    }.getOrNull()
                    if (result == null) callback.onFailure(TicketApiException("VM taslak listesi çözümlenemedi.", response.code))
                    else callback.onSuccess(result)
                }
            },
            onFailure = callback::onFailure
        )
    }

    fun submitDraft(draftId: String, callback: Callback<String>) {
        call(
            "POST", "/v1/tickets/drafts/$draftId/submit", "{}".toByteArray(Charsets.UTF_8),
            extraHeaders = mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
            onResponse = { response ->
                if (response.code !in setOf(200, 201)) callback.onFailure(httpError(response))
                else {
                    val ticketId = runCatching {
                        org.json.JSONObject(response.body).getJSONObject("ticket").optString("ticket_id")
                    }.getOrNull().orEmpty()
                    if (ticketId.isBlank()) callback.onFailure(TicketApiException("VM ticket kimliğini döndürmedi.", response.code))
                    else callback.onSuccess(ticketId)
                }
            },
            onFailure = callback::onFailure
        )
    }

    fun discardDraft(draftId: String, callback: Callback<Unit>) {
        call(
            "POST", "/v1/tickets/drafts/$draftId/discard", "{}".toByteArray(Charsets.UTF_8),
            onResponse = { response ->
                if (response.code == 200) callback.onSuccess(Unit)
                else callback.onFailure(httpError(response))
            },
            onFailure = callback::onFailure
        )
    }

    fun ticketImage(ticketId: String, imageId: String, callback: Callback<ByteArray>) {
        call("GET", "/v1/tickets/$ticketId/images/$imageId", ByteArray(0),
            onResponse = { response ->
                if (response.code != 200) callback.onFailure(httpError(response))
                else callback.onSuccess(response.raw)
            },
            onFailure = callback::onFailure
        )
    }

    fun tickets(status: String, limit: Int = 100, callback: Callback<TicketPage>) {
        val safeStatus = if (status == "history") "history" else "active"
        val safeLimit = limit.coerceIn(1, 100)
        call("GET", "/v1/tickets?status=$safeStatus&limit=$safeLimit", ByteArray(0),
            onResponse = { response ->
                if (response.code != 200) callback.onFailure(httpError(response))
                else {
                    val json = runCatching { org.json.JSONObject(response.body) }.getOrNull()
                    if (json == null) callback.onFailure(TicketApiException("Sunucu yanıtı çözümlenemedi.", response.code))
                    else callback.onSuccess(json.toTicketPage())
                }
            },
            onFailure = callback::onFailure
        )
    }

    fun ticket(uuid: String, callback: Callback<TicketDetail>) {
        call("GET", "/v1/tickets/$uuid", ByteArray(0),
            onResponse = { response ->
                when (response.code) {
                    200 -> {
                        val json = runCatching { org.json.JSONObject(response.body) }.getOrNull()
                        if (json == null) callback.onFailure(TicketApiException("Tiket ayrıntısı çözümlenemedi.", response.code))
                        else callback.onSuccess(json.toTicketDetail())
                    }
                    404 -> callback.onFailure(TicketApiException("Tiket bulunamadı.", 404))
                    else -> callback.onFailure(httpError(response))
                }
            },
            onFailure = callback::onFailure
        )
    }

    fun events(uuid: String, after: Long, limit: Int = 100, callback: Callback<TicketEvents>) {
        val safeAfter = after.coerceAtLeast(0)
        val safeLimit = limit.coerceIn(1, 100)
        call("GET", "/v1/tickets/$uuid/events?after=$safeAfter&limit=$safeLimit", ByteArray(0),
            onResponse = { response ->
                if (response.code != 200) callback.onFailure(httpError(response))
                else {
                    val json = runCatching { org.json.JSONObject(response.body) }.getOrNull()
                    if (json == null) callback.onFailure(TicketApiException("Olay kayıtları çözümlenemedi.", response.code))
                    else callback.onSuccess(json.toTicketEvents())
                }
            },
            onFailure = callback::onFailure
        )
    }

    fun reply(uuid: String, note: String, callback: Callback<Unit>) {
        val body = org.json.JSONObject().put("note", note).toString().toByteArray(Charsets.UTF_8)
        call("POST", "/v1/tickets/$uuid/reply", body,
            extraHeaders = mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
            onResponse = { response ->
                if (response.code in setOf(200, 201, 202, 204)) callback.onSuccess(Unit)
                else callback.onFailure(httpError(response))
            },
            onFailure = callback::onFailure
        )
    }

    fun cancel(uuid: String, callback: Callback<Unit>) {
        call("POST", "/v1/tickets/$uuid/cancel", "{}".toByteArray(Charsets.UTF_8),
            onResponse = { response ->
                if (response.code in setOf(200, 202, 204)) callback.onSuccess(Unit)
                else callback.onFailure(httpError(response))
            },
            onFailure = callback::onFailure
        )
    }

    private fun call(
        method: String,
        pathAndQuery: String,
        body: ByteArray,
        contentType: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        signed: Boolean = true,
        onProgress: ((written: Long, total: Long) -> Unit)? = null,
        onResponse: (TicketHttpResponse) -> Unit,
        onFailure: (TicketApiException) -> Unit
    ) {
        executor.execute {
            val requestId = UUID.randomUUID().toString()
            val startedAt = SystemClock.elapsedRealtime()
            trace("ticket_http_started", "INFO", "Tiket API isteği başlatıldı.",
                org.json.JSONObject()
                    .put("requestId", requestId)
                    .put("method", method)
                    .put("path", pathAndQuery.substringBefore('?'))
                    .put("requestBytes", body.size)
                    .put("signed", signed))
            try {
                val totalBytes = body.size.toLong()
                var lastProgressAt = 0L
                fun reportProgress(written: Long) {
                    if (onProgress == null) return
                    val now = SystemClock.elapsedRealtime()
                    val done = totalBytes > 0 && written >= totalBytes
                    if (!done && now - lastProgressAt < 200) return
                    lastProgressAt = now
                    mainHandler.post { onProgress(written, totalBytes) }
                }
                val builder = Request.Builder().url("$TICKET_API_BASE_URL$pathAndQuery").header("Accept", "application/json")
                val requestBody = if (method == "GET" || method == "HEAD") null else {
                    val raw = body.toRequestBody((contentType?.toMediaType() ?: jsonMediaType))
                    if (onProgress == null) raw
                    else object : okhttp3.RequestBody() {
                        override fun contentType() = raw.contentType()
                        override fun contentLength(): Long = raw.contentLength()
                        override fun writeTo(sink: okio.BufferedSink) {
                            val counting = object : ForwardingSink(sink) {
                                private var written = 0L
                                override fun write(source: okio.Buffer, byteCount: Long) {
                                    super.write(source, byteCount)
                                    written += byteCount
                                    reportProgress(written)
                                }
                            }
                            val buffered = counting.buffer()
                            raw.writeTo(buffered)
                            buffered.emit()
                        }
                    }
                }
                builder.method(method, requestBody)
                if (body.isNotEmpty()) builder.header("Content-Type", contentType ?: "application/json; charset=utf-8")
                if (signed) {
                    val deviceId = TicketDeviceKeys.registeredDeviceId(context)
                        ?: throw TicketApiException("AI bağlantısı etkin değil. AI erişim parolanızla bağlanın.")
                    val accessToken = TicketDeviceKeys.accessToken(context)
                        ?: throw TicketApiException("AI oturumu bulunamadı. Yeniden bağlanın.")
                    builder.header("Authorization", "Bearer " + accessToken)
                    TicketSigner.headers(context, deviceId, method, pathAndQuery, body)
                        .forEach { (name, value) -> builder.header(name, value) }
                }
                extraHeaders.forEach { (name, value) -> builder.header(name, value) }

                client.newCall(builder.build()).execute().use { response ->
                    // OkHttp response bodies are one-shot streams. Read them exactly
                    // once, then derive both the decoded text and raw bytes from that copy.
                    val rawBody = response.body?.bytes() ?: ByteArray(0)
                    val responseBody = rawBody.toString(Charsets.UTF_8)
                    val elapsedMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0)
                    trace(
                        if (response.code in 200..299) "ticket_http_response" else "ticket_http_error_response",
                        if (response.code in 200..299) "INFO" else "ERROR",
                        "Tiket API yanıt verdi: HTTP " + response.code + ".",
                        org.json.JSONObject()
                            .put("requestId", requestId)
                            .put("method", method)
                            .put("path", pathAndQuery.substringBefore('?'))
                            .put("httpCode", response.code)
                            .put("durationMs", elapsedMs)
                            .put("responseBytes", responseBody.toByteArray(Charsets.UTF_8).size))
                    val copy = TicketHttpResponse(response.code, response.message, responseBody, rawBody)
                    if (signed && (copy.code == 401 || copy.code == 403)) TicketDeviceKeys.markUnregistered(context)
                    mainHandler.post { onResponse(copy) }
                }
            } catch (error: Exception) {
                val apiError = if (error is TicketApiException) error else networkError(error)
                trace("ticket_http_exception", "ERROR", "Tiket API isteği tamamlanamadı.",
                    org.json.JSONObject()
                        .put("requestId", requestId)
                        .put("method", method)
                        .put("path", pathAndQuery.substringBefore('?'))
                        .put("durationMs", (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0))
                        .put("errorType", error.javaClass.simpleName)
                        .put("errorMessage", (error.message ?: apiError.message).take(180))
                        .put("httpCode", apiError.httpCode ?: org.json.JSONObject.NULL))
                mainHandler.post { onFailure(apiError) }
            }
        }
    }

    private fun httpError(response: TicketHttpResponse): TicketApiException {
        val detail = runCatching {
            val json = org.json.JSONObject(response.body)
            json.optString("message").ifBlank { json.optJSONObject("error")?.optString("message").orEmpty() }
        }.getOrNull().orEmpty()
        return when (response.code) {
            400 -> TicketApiException(detail.ifBlank { "Gönderilen bilgiler geçersiz." }, 400)
            401 -> TicketApiException(detail.ifBlank { "AI oturumu geçersiz veya süresi dolmuş. AI erişim parolanızla yeniden bağlanın." }, 401)
            403 -> TicketApiException(detail.ifBlank { "Bu cihazın AI erişim yetkisi yok." }, 403)
            404 -> TicketApiException("İstenen tiket bulunamadı.", 404)
            409 -> TicketApiException(detail.ifBlank { "İşlem çakıştı. Listeyi yenileyin." }, 409)
            413 -> TicketApiException("Tanılama kaydı çok büyük. Daha kısa log özetiyle tekrar deneyin.", 413)
            429 -> TicketApiException(detail.ifBlank { "Çok fazla eşleştirme denemesi. 10 dakika bekleyin." }, 429)
            in 500..599 -> TicketApiException("Sunucu geçici bir hata verdi (${response.code}). Daha sonra tekrar deneyin.", response.code)
            else -> TicketApiException(detail.ifBlank { "Sunucu yanıtı: ${response.code} ${response.message}" }, response.code)
        }
    }

    private fun networkError(error: Exception): TicketApiException = when (error) {
        is SocketTimeoutException -> TicketApiException("İstek zaman aşımına uğradı. Daha sonra tekrar deneyin.", cause = error)
        is UnknownHostException -> TicketApiException("Sunucu adresine ulaşılamadı. İnternet bağlantısını kontrol edin.", cause = error)
        is IOException -> TicketApiException("Sunucu bağlantısı kesildi. İnternet bağlantısını kontrol edin.", cause = error)
        else -> TicketApiException("Ağ hatası: ${error.message ?: error.javaClass.simpleName}", cause = error)
    }
}
