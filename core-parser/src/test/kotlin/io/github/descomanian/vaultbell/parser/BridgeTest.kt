package io.github.descomanian.vaultbell.parser

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BridgeTest {
    private val export =
        listOf(
            "vaultbell-tasks 1",
            "vault Mein Vault",
            "exported 1798540000000",
            "ack 7-100",
            "@ Projekte/Abgabe & Co.md",
            "0 ---",
            "2 reminder: 2026-11-20T18:30",
            "4 ---",
            "9 \t- [ ] Zahnarzt  (@2026-11-14 18:30)  ",
            "@ Haus.md",
            "3 - [ ] Müll 🔁 every week ⏰ 2026-11-18 07:00",
            "end 10",
            ""
        ).joinToString("\n")

    @Test
    fun decodesExport() {
        val tasks = BridgeCodec.decodeTasks(export)!!
        assertEquals("Mein Vault", tasks.vaultName)
        assertEquals(1798540000000L, tasks.exportedAt)
        assertEquals(setOf("7-100"), tasks.acknowledged)
        assertEquals(listOf("Projekte/Abgabe & Co.md", "Haus.md"), tasks.notes.map { it.path })
        assertEquals("\t- [ ] Zahnarzt  (@2026-11-14 18:30)  ", tasks.notes[0].lines[9])
    }

    @Test
    fun parserSeesOriginalLineNumbers() {
        val options = ParserOptions(enabledFormats = ReminderFormat.entries.toSet())
        val notes = BridgeCodec.decodeTasks(export)!!.notes
        val first = ReminderParser(options).parse(notes[0].toContent(), "Abgabe & Co")
        assertEquals(listOf(2, 9), first.map { it.lineNumber })
        assertEquals(listOf("Abgabe & Co", "Zahnarzt"), first.map { it.title })
        assertEquals(LocalDateTime.of(2026, 11, 14, 18, 30), first[1].dateTime)
        assertEquals(lineHashOf("\t- [ ] Zahnarzt  (@2026-11-14 18:30)"), first[1].lineHash)
        assertEquals(Recurrence.WEEKLY, ReminderParser(options).parse(notes[1].toContent()).single().recurrence)
    }

    @Test
    fun incompleteFilesAreRejected() {
        assertNull(BridgeCodec.decodeTasks(""))
        assertNull(BridgeCodec.decodeTasks(export.replace("vaultbell-tasks 1", "vaultbell-tasks 2")))
        for (length in 0 until export.length - 1) assertNull("cut at $length", BridgeCodec.decodeTasks(export.take(length)))
        assertNull(BridgeCodec.decodeTasks(export.replace("9 \t- [ ]", "99999999 \t- [ ]")))
    }

    @Test
    fun emptyVaultIsValid() {
        assertEquals(emptyList<BridgeNote>(), BridgeCodec.decodeTasks("vaultbell-tasks 1\nvault V\nexported 1\nend 2\n")!!.notes)
    }

    @Test
    fun doneRoundTrip() {
        val entries =
            listOf(
                BridgeDone("12-1", "A b/c.md", 4, "  - [ ] x (@2026-11-14)  "),
                BridgeDone("13-2", "@ odd.md", 0, "> - [ ] y (@2026-11-14)")
            )
        assertEquals(entries, BridgeCodec.decodeDone(BridgeCodec.encodeDone(entries)))
        assertEquals(emptyList<BridgeDone>(), BridgeCodec.decodeDone(BridgeCodec.encodeDone(emptyList())))
        assertNull(BridgeCodec.decodeDone(BridgeCodec.encodeDone(entries).dropLast(3)))
    }

    @Test
    fun fingerprintFollowsTextAndPosition() {
        val note = BridgeNote("a.md", mapOf(1 to "- [ ] x"))
        assertEquals(note.fingerprint(), BridgeNote("b.md", mapOf(1 to "- [ ] x")).fingerprint())
        assertNotEquals(note.fingerprint(), BridgeNote("a.md", mapOf(2 to "- [ ] x")).fingerprint())
        assertNotEquals(note.fingerprint(), BridgeNote("a.md", mapOf(1 to "- [ ] y")).fingerprint())
    }
}
