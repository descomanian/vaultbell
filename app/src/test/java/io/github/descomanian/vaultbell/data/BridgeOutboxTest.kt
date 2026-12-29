package io.github.descomanian.vaultbell.data

import io.github.descomanian.vaultbell.data.db.ReminderEntity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BridgeOutboxTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun outbox() = BridgeOutbox(File(folder.root, "sub/done.txt")) { 100L }

    private fun reminder(id: Long) =
        ReminderEntity(
            id = id,
            fileUri = "bridge:a.md",
            relativePath = "a.md",
            lineNumber = 3,
            title = "x",
            rawLine = "- [ ] x (@2026-11-14)",
            lineHash = "h",
            dueAt = 0,
            hasExplicitTime = false,
            format = "REMINDER_PLUGIN"
        )

    @Test
    fun entriesSurviveRestart() {
        outbox().add(reminder(1))
        assertEquals(listOf("1-100"), outbox().entries().map { it.id })
    }

    @Test
    fun undoRemovesOnlyThisReminder() {
        val box = outbox()
        box.add(reminder(1))
        box.add(reminder(11))
        box.remove(1)
        assertEquals(listOf("11-100"), box.entries().map { it.id })
    }

    @Test
    fun acknowledgedEntriesAreDropped() {
        val box = outbox()
        box.add(reminder(1))
        box.add(reminder(2))
        box.acknowledge(setOf("1-100", "unknown"))
        assertEquals(listOf("2-100"), box.entries().map { it.id })
        box.clear()
        assertTrue(box.entries().isEmpty())
    }
}
