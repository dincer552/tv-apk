package com.dincer552.tvremote

import org.json.JSONArray
import org.json.JSONObject

data class Ticket(
    val ticket_id: String,
    val title: String,
    val status: String,
    val app_version: String?,
    val created_at: String?,
    val updated_at: String?
)

data class TicketMessage(
    val sender: String,
    val kind: String?,
    val body: String,
    val created_at: String?
)

data class TicketAttempt(
    val attempt_number: Int,
    val status: String,
    val worker: String?,
    val started_at: String?,
    val ended_at: String?,
    val result: String?,
    val branch: String?,
    val commit_sha: String?
)

data class TicketArtifact(
    val kind: String,
    val url: String?,
    val commit_sha: String?,
    val apk_sha256: String?,
    val metadata: Map<String, Any?>?
)

data class TicketWorkflowStage(
    val key: String,
    val label: String,
    val status: String,
    val message: String?,
    val updated_at: String?,
    val evidence: Map<String, Any?>?
)

data class TicketDetail(
    val ticket: Ticket,
    val messages: List<TicketMessage>,
    val attempts: List<TicketAttempt>,
    val artifacts: List<TicketArtifact>,
    val workflow: List<TicketWorkflowStage> = emptyList()
)

data class TicketDraft(
    val draft_id: String,
    val title: String,
    val note: String,
    val status: String,
    val app_version: String?,
    val log_upload_id: String?,
    val log_verified: Boolean,
    val log_local_date: String?,
    val log_sha256: String?,
    val log_source_sha256: String?,
    val log_stored_bytes: Long,
    val log_uncompressed_bytes: Long,
    val log_event_count: Long,
    val image_count: Int,
    val created_at: String?,
    val updated_at: String?,
    val expires_at: String?
)

fun JSONObject.toTicketDraft(): TicketDraft = TicketDraft(
    draft_id = optString("draft_id", ""),
    title = optString("title", "İsimsiz taslak"),
    note = optString("note", ""),
    status = optString("status", "draft"),
    app_version = optStringNull("app_version"),
    log_upload_id = optStringNull("log_upload_id"),
    log_verified = optBoolean("log_verified", !optString("log_sha256").isNullOrBlank()),
    log_local_date = optStringNull("log_local_date"),
    log_sha256 = optStringNull("log_sha256"),
    log_source_sha256 = optStringNull("log_source_sha256"),
    log_stored_bytes = optLong("log_stored_bytes", 0L),
    log_uncompressed_bytes = optLong("log_uncompressed_bytes", 0L),
    log_event_count = optLong("log_event_count", 0L),
    image_count = optInt("image_count", optJSONArray("images")?.length() ?: 0),
    created_at = optStringNull("created_at"),
    updated_at = optStringNull("updated_at"),
    expires_at = optStringNull("expires_at")
)

data class TicketPage(val items: List<Ticket>, val total: Int)

data class TicketEvents(val items: List<JSONObject>, val next_after: Long)

object TicketStatus {
    const val QUEUED = "queued"
    const val RUNNING = "running"
    const val NEEDS_USER = "needs_user"
    const val VALIDATING = "validating"
    const val RESOLVED = "resolved"
    const val UNANSWERED = "unanswered"
    const val FAILED = "failed"
    const val CANCELLED = "cancelled"

    val ACTIVE_STATUSES = setOf(QUEUED, RUNNING, NEEDS_USER, VALIDATING)
    val HISTORY_STATUSES = setOf(RESOLVED, UNANSWERED, FAILED, CANCELLED)

    fun isActive(status: String) = status in ACTIVE_STATUSES

    fun color(status: String): Long = when {
        isActive(status) -> 0xFF087CF0L
        status == RESOLVED -> 0xFF20A879L
        status == FAILED || status == UNANSWERED -> 0xFFB3261EL
        status == CANCELLED -> 0xFF9A9A9AL
        else -> 0xFF666666L
    }

    fun label(status: String): String = when (status) {
        QUEUED -> "Sırada"
        RUNNING -> "Qoder çalışıyor"
        NEEDS_USER -> "Yanıt bekleniyor"
        VALIDATING -> "Test ediliyor"
        RESOLVED -> "Çözüldü"
        UNANSWERED -> "Cevapsız"
        FAILED -> "Çözülemedi"
        CANCELLED -> "İptal edildi"
        else -> status
    }
}

private fun JSONObject.optStringNull(key: String): String? =
    when (val value = opt(key)) {
        null, JSONObject.NULL -> null
        else -> value.toString()
    }

fun JSONObject.toTicket(): Ticket = Ticket(
    ticket_id = optString("ticket_id", ""),
    title = optString("title", "İsimsiz tiket"),
    status = optString("status", "unknown"),
    app_version = optStringNull("app_version"),
    created_at = optStringNull("created_at"),
    updated_at = optStringNull("updated_at")
)

fun JSONObject.toMessage(): TicketMessage = TicketMessage(
    sender = optString("sender", "sistem"),
    kind = optStringNull("kind"),
    body = optString("body", ""),
    created_at = optStringNull("created_at")
)

fun JSONObject.toAttempt(): TicketAttempt = TicketAttempt(
    attempt_number = optInt("attempt_number", 0),
    status = optString("status", "unknown"),
    worker = optStringNull("worker"),
    started_at = optStringNull("started_at"),
    ended_at = optStringNull("ended_at"),
    result = optStringNull("result"),
    branch = optStringNull("branch"),
    commit_sha = optStringNull("commit_sha")
)

fun JSONObject.toArtifact(): TicketArtifact {
    val metadata = optJSONObject("metadata")?.run {
        keys().asSequence().associateWith { opt(it) }
    }
    return TicketArtifact(
        kind = optString("kind", "dosya"),
        url = optStringNull("url"),
        commit_sha = optStringNull("commit_sha"),
        apk_sha256 = optStringNull("apk_sha256"),
        metadata = metadata
    )
}

private fun JSONArray.toJsonObjects(): List<JSONObject> =
    (0 until length()).mapNotNull { index -> optJSONObject(index) }

fun JSONObject.toTicketPage(): TicketPage = TicketPage(
    items = (optJSONArray("items") ?: JSONArray()).toJsonObjects().map { it.toTicket() },
    total = optInt("total", -1)
)

private fun JSONObject.toTicketWorkflowStage(): TicketWorkflowStage {
    val evidence = optJSONObject("evidence")?.let { obj ->
        obj.keys().asSequence().associateWith { obj.opt(it) }
    }
    return TicketWorkflowStage(
        key = optString("key", ""),
        label = optString("label", ""),
        status = optString("status", "pending"),
        message = optStringNull("message"),
        updated_at = optStringNull("updated_at"),
        evidence = evidence
    )
}

fun JSONObject.toTicketDetail(): TicketDetail = TicketDetail(
    ticket = optJSONObject("ticket")?.toTicket()
        ?: Ticket("", "Tiket", "unknown", null, null, null),
    messages = (optJSONArray("messages") ?: JSONArray()).toJsonObjects().map { it.toMessage() },
    attempts = (optJSONArray("attempts") ?: JSONArray()).toJsonObjects().map { it.toAttempt() },
    artifacts = (optJSONArray("artifacts") ?: JSONArray()).toJsonObjects().map { it.toArtifact() },
    workflow = (optJSONArray("workflow") ?: JSONArray()).toJsonObjects().map { it.toTicketWorkflowStage() }
)

fun JSONObject.toTicketEvents(): TicketEvents = TicketEvents(
    items = (optJSONArray("items") ?: JSONArray()).toJsonObjects(),
    next_after = optLong("next_after", 0L)
)

fun Ticket.toCacheJson(): JSONObject = JSONObject()
    .put("ticket_id", ticket_id)
    .put("title", title)
    .put("status", status)
    .put("app_version", app_version ?: JSONObject.NULL)
    .put("created_at", created_at ?: JSONObject.NULL)
    .put("updated_at", updated_at ?: JSONObject.NULL)
