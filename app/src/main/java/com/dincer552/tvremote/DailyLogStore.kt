package com.dincer552.tvremote

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

data class DailyLogRecord(val jsonLine: String, val epochMillis: Long, val level: String)
data class DailyLogDay(
    val date: String,
    val bytes: Long,
    val parts: Int,
    val events: Long,
    val errors: Long,
    val warnings: Long
)

/**
 * Append-only daily JSONL store. All writes and retention work run on a single
 * background executor; the growing diagnostic history is never kept in prefs.
 */
class DailyLogStore(
    private val rootDir: File,
    private val nowMillis: () -> Long = System::currentTimeMillis
) : AutoCloseable {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "tv-daily-log-store").apply { isDaemon = true }
    }
    @Volatile private var closed = false
    private var writesSinceCleanup = 0
    // Maintained on the serialized file executor; avoids walking the whole
    // archive for every individual event append.
    private var totalBytesEstimate = 0L

    init {
        rootDir.mkdirs()
        executor.execute { runCatching { pruneExpiredNow() } }
    }

    fun append(record: DailyLogRecord) {
        enqueue {
            appendNow(record)
            writesSinceCleanup++
            if (writesSinceCleanup >= CLEANUP_EVERY_WRITES) {
                writesSinceCleanup = 0
                pruneExpiredNow()
            }
        }
    }

    /**
     * Legacy preference loading/parsing also runs on the file executor.
     * The caller's loader must not touch UI state; its completion is delivered
     * from the same background thread.
     */
    fun migrateLegacy(
        loadRecords: () -> List<DailyLogRecord>,
        onComplete: (Result<List<DailyLogRecord>>) -> Unit
    ) {
        enqueue {
            val result = runCatching {
                val records = loadRecords().sortedBy { it.epochMillis }
                records.forEach(::appendNow)
                pruneExpiredNow()
                records.takeLast(RECENT_MIGRATION_CACHE)
            }
            onComplete(result)
        }
    }

    fun clear() {
        enqueue {
            rootDir.listFiles()?.forEach { child ->
                if (child.isDirectory) child.deleteRecursively() else child.delete()
            }
            writesSinceCleanup = 0
            totalBytesEstimate = 0L
        }
    }

    /** Blocking entry point for WorkManager/background export code only. */
    fun runCleanupNow() {
        if (closed) return
        executor.submit { pruneExpiredNow() }.get(60, TimeUnit.SECONDS)
    }

    fun awaitIdle(timeoutMillis: Long = 10_000): Boolean {
        if (closed) return true
        return runCatching {
            executor.submit { Unit }.get(timeoutMillis, TimeUnit.MILLISECONDS)
            true
        }.getOrDefault(false)
    }

    fun listDays(): List<DailyLogDay> {
        awaitIdle()
        if (!rootDir.isDirectory) return emptyList()
        return rootDir.listFiles()
            .orEmpty()
            .filter { it.isDirectory && DATE_PATTERN.matcher(it.name).matches() }
            .mapNotNull { dayDir ->
                val parts = dayDir.listFiles()?.filter { it.isFile && PART_PATTERN.matcher(it.name).matches() }.orEmpty()
                if (parts.isEmpty()) null else {
                    val counts = parts.fold(0L to 0L) { total, file ->
                        val levels = countLevels(file)
                        (total.first + levels.first) to (total.second + levels.second)
                    }
                    DailyLogDay(
                        date = dayDir.name,
                        bytes = parts.sumOf { it.length() },
                        parts = parts.size,
                        events = parts.sumOf(::countLines),
                        errors = counts.first,
                        warnings = counts.second
                    )
                }
            }
            .sortedByDescending { it.date }
    }

    /** Caller should invoke this from Dispatchers.IO; lines are streamed from disk. */
    fun readDayLines(date: String): Sequence<String> {
        require(DATE_PATTERN.matcher(date).matches()) { "Invalid log date" }
        val dir = File(rootDir, date)
        val files = dir.listFiles().orEmpty()
            .filter { it.isFile && PART_PATTERN.matcher(it.name).matches() }
            .sortedBy { it.name }
        return sequence {
            files.forEach { file ->
                BufferedReader(InputStreamReader(FileInputStream(file), StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isNotBlank()) yield(line)
                    }
                }
            }
        }
    }

    fun storedBytes(): Long = rootDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun enqueue(action: () -> Unit) {
        if (closed) return
        runCatching { executor.execute { runCatching(action) } }
    }

    private fun appendNow(record: DailyLogRecord) {
        val now = nowMillis()
        if (record.epochMillis < now - RETENTION_MILLIS) return

        val safeLine = record.jsonLine.trimEnd()
        if (safeLine.isEmpty()) return
        var bytes = (safeLine + "\n").toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > MAX_EVENT_BYTES) {
            val compact = """{"timestamp":"${Instant.ofEpochMilli(record.epochMillis)}","epochMillis":${record.epochMillis},"level":"${record.level.take(16)}","event":"log_event_truncated","message":"Tek bir log olayı ${bytes.size} baytı aştığı için kısaltıldı."}"""
            bytes = (compact + "\n").toByteArray(StandardCharsets.UTF_8)
        }

        val date = dateFor(record.epochMillis)
        val dayDir = File(rootDir, date)
        if (!dayDir.exists() && !dayDir.mkdirs()) return
        val currentBytes = jsonlFiles(dayDir).sumOf { it.length() }
        val critical = record.level.equals("ERROR", true) || record.level.equals("WARN", true)
        val dailyLimit = if (critical) MAX_DAILY_BYTES else MAX_DAILY_BYTES - CRITICAL_RESERVE_BYTES
        if (currentBytes + bytes.size > dailyLimit) return

        val parts = jsonlFiles(dayDir)
        var target = parts.lastOrNull()
        if (target == null || target.length() + bytes.size > MAX_PART_BYTES) {
            val maxPart = parts.maxOfOrNull { file ->
                val matcher = PART_NUMBER.matcher(file.name)
                if (matcher.matches()) matcher.group(1)?.toIntOrNull() ?: 0 else 0
            } ?: 0
            target = File(dayDir, "part-%04d.jsonl".format(maxPart + 1))
        }
        runCatching {
            FileOutputStream(target, true).use { output ->
                output.write(bytes)
            }
        }.getOrElse { return }

        totalBytesEstimate += bytes.size
        if (totalBytesEstimate > MAX_TOTAL_BYTES) enforceTotalLimit(date)
    }

    private fun pruneExpiredNow() {
        if (!rootDir.exists()) return
        val cutoff = nowMillis() - RETENTION_MILLIS
        rootDir.listFiles()?.filter { it.isDirectory && DATE_PATTERN.matcher(it.name).matches() }?.forEach { dayDir ->
            dayDir.listFiles()?.filter { it.isFile && it.name.endsWith(".jsonl") }?.forEach { file ->
                val temp = File(file.parentFile, file.name + ".prune")
                var kept = 0L
                runCatching {
                    BufferedReader(InputStreamReader(FileInputStream(file), StandardCharsets.UTF_8)).use { reader ->
                        BufferedWriter(OutputStreamWriter(FileOutputStream(temp), StandardCharsets.UTF_8)).use { writer ->
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isBlank()) continue
                                val eventTime = epochMillisFromLine(line) ?: dayStartMillis(dayDir.name)
                                if (eventTime >= cutoff) {
                                    writer.write(line)
                                    writer.newLine()
                                    kept++
                                }
                            }
                        }
                    }
                    if (kept == 0L) {
                        temp.delete()
                        file.delete()
                    } else if (!temp.renameTo(file)) {
                        file.delete()
                        temp.renameTo(file)
                    }
                }.onFailure {
                    temp.delete()
                    // Preserve original file if retention rewrite fails.
                }
            }
            dayDir.listFiles()?.filter { it.isFile && it.name.endsWith(".prune") }?.forEach { it.delete() }
            if (dayDir.listFiles().isNullOrEmpty()) dayDir.delete()
        }
        totalBytesEstimate = storedBytes()
        enforceTotalLimit(null)
    }

    private fun enforceTotalLimit(currentDate: String?) {
        var bytes = totalBytesEstimate
        if (bytes <= MAX_TOTAL_BYTES) return
        val days = rootDir.listFiles().orEmpty()
            .filter { it.isDirectory && DATE_PATTERN.matcher(it.name).matches() && it.name != currentDate }
            .sortedBy { it.name }
        for (dir in days) {
            if (bytes <= MAX_TOTAL_BYTES) break
            val size = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            dir.deleteRecursively()
            bytes -= size
        }
        if (bytes > MAX_TOTAL_BYTES && currentDate != null) {
            jsonlFiles(File(rootDir, currentDate)).sortedBy { it.name }.forEach { file ->
                if (bytes > MAX_TOTAL_BYTES) {
                    val size = file.length()
                    file.delete()
                    bytes -= size
                }
            }
        }
        totalBytesEstimate = bytes.coerceAtLeast(0L)
    }

    private fun jsonlFiles(dir: File): List<File> =
        dir.listFiles().orEmpty().filter { it.isFile && PART_PATTERN.matcher(it.name).matches() }.sortedBy { it.name }

    private fun countLines(file: File): Long {
        var count = 0L
        runCatching {
            BufferedReader(InputStreamReader(FileInputStream(file), StandardCharsets.UTF_8)).use { reader ->
                while (reader.readLine() != null) count++
            }
        }
        return count
    }

    private fun countLevels(file: File): Pair<Long, Long> {
        var errors = 0L
        var warnings = 0L
        runCatching {
            BufferedReader(InputStreamReader(FileInputStream(file), StandardCharsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (ERROR_LEVEL_PATTERN.matcher(line).find()) errors++
                    else if (WARN_LEVEL_PATTERN.matcher(line).find()) warnings++
                }
            }
        }
        return errors to warnings
    }

    private fun epochMillisFromLine(line: String): Long? {
        val matcher = EPOCH_PATTERN.matcher(line)
        return if (matcher.find()) matcher.group(1)?.toLongOrNull() else null
    }

    private fun dateFor(epochMillis: Long): String =
        Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).toLocalDate().format(DateTimeFormatter.ISO_LOCAL_DATE)

    private fun dayStartMillis(date: String): Long =
        runCatching { LocalDate.parse(date).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli() }.getOrDefault(0L)

    override fun close() {
        closed = true
        executor.shutdown()
        runCatching { executor.awaitTermination(3, TimeUnit.SECONDS) }
    }

    companion object {
        const val MAX_PART_BYTES = 2L * 1024 * 1024
        const val MAX_DAILY_BYTES = 10L * 1024 * 1024
        const val MAX_TOTAL_BYTES = 70L * 1024 * 1024
        const val MAX_EVENT_BYTES = 128 * 1024
        private const val CRITICAL_RESERVE_BYTES = 1L * 1024 * 1024
        private const val RETENTION_MILLIS = 7L * 24 * 60 * 60 * 1000
        private const val CLEANUP_EVERY_WRITES = 256
        private const val RECENT_MIGRATION_CACHE = 1200
        private val DATE_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$")
        private val PART_PATTERN = Pattern.compile("^part-\\d{4}\\.jsonl$")
        private val PART_NUMBER = Pattern.compile("^part-(\\d{4})\\.jsonl$")
        private val EPOCH_PATTERN = Pattern.compile("\\\"epochMillis\\\"\\s*:\\s*(-?\\d+)")
        private val ERROR_LEVEL_PATTERN = Pattern.compile("\"level\"\\s*:\\s*\"ERROR\"")
        private val WARN_LEVEL_PATTERN = Pattern.compile("\"level\"\\s*:\\s*\"WARN\"")
    }
}
