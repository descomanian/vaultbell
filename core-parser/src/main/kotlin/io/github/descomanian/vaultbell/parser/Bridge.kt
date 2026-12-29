package io.github.descomanian.vaultbell.parser

/**
 * One note in the handover from the "Vaultbell Bridge" plugin. [lines] maps 0-based line numbers of the original note
 * to the raw text: open tasks with a date and the date properties of the frontmatter, nothing else.
 */
data class BridgeNote(
    val path: String,
    val lines: Map<Int, String>
) {
    /** The note with every line that was not handed over left empty, so the normal parser sees the original line numbers. */
    fun toContent(): String {
        val last = lines.keys.maxOrNull() ?: return ""
        return (0..last).joinToString("\n") { lines[it].orEmpty() }
    }

    /** Changes when a handed-over line changes or moves (used instead of a file time). */
    fun fingerprint(): Long =
        Lines
            .hash(lines.entries.sortedBy { it.key }.joinToString("\n") { "${it.key} ${it.value}" })
            .toULong(HEX)
            .toLong()

    private companion object {
        const val HEX = 16
    }
}

/** Written by the plugin, read by Vaultbell. */
data class BridgeTasks(
    val vaultName: String,
    val exportedAt: Long,
    /** Ids of [BridgeDone] entries the plugin has dealt with; Vaultbell drops them from its list. */
    val acknowledged: Set<String>,
    val notes: List<BridgeNote>
)

/** A one-time task completed in Vaultbell that the plugin should check off in the note. */
data class BridgeDone(
    val id: String,
    val path: String,
    val lineNumber: Int,
    val rawLine: String
)

/**
 * Text format of the two handover files, see docs/bridge.md. Line based, because a raw task line never contains a line
 * break. The closing `end` line with the entry count makes half-written files recognizable: they decode to null.
 *
 * Each file has exactly one writer ([TASKS_FILE]: plugin, [DONE_FILE]: Vaultbell), so there are no write conflicts.
 */
object BridgeCodec {
    const val TASKS_FILE = "vaultbell-tasks.txt"
    const val DONE_FILE = "vaultbell-done.txt"

    private const val TASKS_HEADER = "vaultbell-tasks 1"
    private const val DONE_HEADER = "vaultbell-done 1"
    private const val NOTE = "@ "
    private const val END = "end "
    private const val VAULT = "vault "
    private const val EXPORTED = "exported "
    private const val ACK = "ack "

    /** Protects memory: [BridgeNote.toContent] allocates one entry per line. */
    private const val MAX_LINE_NUMBER = 1_000_000
    private const val DONE_FIELDS = 3

    fun decodeTasks(text: String): BridgeTasks? {
        val body = body(text, TASKS_HEADER) ?: return null
        val firstNote = body.indexOfFirst { it.startsWith(NOTE) }.let { if (it < 0) body.size else it }
        val header = body.subList(0, firstNote)
        val vault = header.firstOrNull { it.startsWith(VAULT) }?.removePrefix(VAULT) ?: return null
        val exportedAt = header.firstOrNull { it.startsWith(EXPORTED) }?.removePrefix(EXPORTED)?.toLongOrNull() ?: 0L
        val notes = notes(body.subList(firstNote, body.size)) ?: return null
        return BridgeTasks(
            vaultName = vault,
            exportedAt = exportedAt,
            acknowledged = header.filter { it.startsWith(ACK) }.map { it.removePrefix(ACK) }.toSet(),
            notes = notes
        )
    }

    /** Null if an entry has no valid line number. */
    private fun notes(entries: List<String>): List<BridgeNote>? {
        val notes = LinkedHashMap<String, MutableMap<Int, String>>()
        var lines: MutableMap<Int, String>? = null
        for (entry in entries) {
            if (entry.startsWith(NOTE)) {
                lines = notes.getOrPut(entry.removePrefix(NOTE)) { LinkedHashMap() }
            } else {
                val number = lineNumber(entry.substringBefore(' ')) ?: return null
                lines?.put(number, entry.substringAfter(' ', ""))
            }
        }
        return notes.map { (path, content) -> BridgeNote(path, content) }
    }

    fun encodeDone(entries: List<BridgeDone>): String =
        buildString {
            append(DONE_HEADER).append('\n')
            for (e in entries) {
                append(NOTE).append(e.path).append('\n')
                append(e.id).append(' ').append(e.lineNumber).append(' ').append(e.rawLine).append('\n')
            }
            append(END).append(entries.size * 2).append('\n')
        }

    fun decodeDone(text: String): List<BridgeDone>? {
        val body = body(text, DONE_HEADER) ?: return null
        var path = ""
        val result = ArrayList<BridgeDone>()
        for (entry in body) {
            if (entry.startsWith(NOTE)) {
                path = entry.removePrefix(NOTE)
            } else {
                val fields = entry.split(' ', limit = DONE_FIELDS)
                val number = fields.getOrNull(1)?.let(::lineNumber)
                if (fields.size != DONE_FIELDS || number == null) return null
                result += BridgeDone(fields[0], path, number, fields[2])
            }
        }
        return result
    }

    private fun lineNumber(text: String): Int? = text.toIntOrNull()?.takeIf { it in 0..MAX_LINE_NUMBER }

    /** Lines between header and `end`, or null if the header or the entry count does not match (incomplete file). */
    private fun body(
        text: String,
        header: String
    ): List<String>? {
        val lines = text.removeSuffix("\n").split('\n')
        val complete = lines.size >= 2 && lines.first() == header && lines.last() == END + (lines.size - 2)
        return if (complete) lines.subList(1, lines.size - 1) else null
    }
}
