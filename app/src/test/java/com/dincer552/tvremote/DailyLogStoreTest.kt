package com.dincer552.tvremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant

class DailyLogStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun writesEventsIntoSeparateDailyJsonlFiles() {
        val root = temp.newFolder("logs")
        val now = System.currentTimeMillis()
        DailyLogStore(root) { now }.use { store ->
            store.append(record(now, "INFO", "today"))
            store.append(record(now, "ERROR", "today-error"))
            store.append(record(now, "WARN", "today-warning"))
            store.append(record(now - 24 * 60 * 60 * 1000L, "ERROR", "yesterday"))
            assertTrue(store.awaitIdle())
            val days = store.listDays()
            assertEquals(2, days.size)
            val today = days.first()
            val yesterday = days.last()
            assertEquals(3L, today.events)
            assertEquals(1L, today.errors)
            assertEquals(1L, today.warnings)
            assertEquals(1L, yesterday.events)
            assertEquals(1L, yesterday.errors)
            assertTrue(today.parts == 1 && yesterday.parts == 1)
            assertTrue(store.readDayLines(today.date).first().contains("today"))
        }
    }

    @Test fun splitsFilesAtPartLimit() {
        val root = temp.newFolder("split")
        val now = System.currentTimeMillis()
        val payload = "x".repeat(48 * 1024)
        DailyLogStore(root) { now }.use { store ->
            repeat(48) { store.append(record(now, "INFO", payload)) }
            assertTrue(store.awaitIdle(30_000))
            val day = store.listDays().single()
            assertTrue(day.parts >= 2)
            assertTrue(day.bytes <= DailyLogStore.MAX_DAILY_BYTES)
        }
    }

    @Test fun retentionRemovesEventsOlderThanSevenDays() {
        val root = temp.newFolder("retention")
        val now = System.currentTimeMillis()
        DailyLogStore(root) { now }.use { store ->
            store.append(record(now - 8L * 24 * 60 * 60 * 1000, "ERROR", "expired"))
            store.append(record(now - 2L * 24 * 60 * 60 * 1000, "INFO", "recent"))
            assertTrue(store.awaitIdle())
            store.runCleanupNow()
            val lines = store.listDays().flatMap { day -> store.readDayLines(day.date).toList() }
            assertEquals(1, lines.size)
            assertTrue(lines.single().contains("recent"))
            assertFalse(lines.any { it.contains("expired") })
        }
    }

    @Test fun clearRemovesAllArchives() {
        val root = temp.newFolder("clear")
        val now = System.currentTimeMillis()
        DailyLogStore(root) { now }.use { store ->
            store.append(record(now, "ERROR", "clear-me"))
            assertTrue(store.awaitIdle())
            store.clear()
            assertTrue(store.awaitIdle())
            assertTrue(store.listDays().isEmpty())
        }
    }

    private fun record(epoch: Long, level: String, message: String): DailyLogRecord {
        val timestamp = Instant.ofEpochMilli(epoch).toString()
        val json = """{"timestamp":"$timestamp","epochMillis":$epoch,"level":"$level","event":"test","message":"$message"}"""
        return DailyLogRecord(json, epoch, level)
    }
}
