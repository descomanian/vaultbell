package io.github.descomanian.vaultbell.data

import io.github.descomanian.vaultbell.data.db.ReminderEntity
import io.github.descomanian.vaultbell.parser.BridgeCodec
import io.github.descomanian.vaultbell.parser.BridgeDone
import java.io.File

/**
 * Tasks completed in Vaultbell that the Obsidian plugin still has to check off (vaults in Obsidian's app storage).
 * Kept in the app's private storage; the file in the handover folder is only a copy and can be rebuilt at any time.
 */
class BridgeOutbox(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis
) {
    @Synchronized
    fun entries(): List<BridgeDone> = if (file.exists()) BridgeCodec.decodeDone(file.readText()).orEmpty() else emptyList()

    @Synchronized
    fun add(e: ReminderEntity) {
        val entry = BridgeDone(id = "${e.id}-${clock()}", path = e.relativePath, lineNumber = e.lineNumber, rawLine = e.rawLine)
        save(entries().filterNot { it.belongsTo(e.id) } + entry)
    }

    /** Undo: the plugin has not picked the entry up yet, or its line is simply gone from the next export. */
    @Synchronized
    fun remove(reminderId: Long) = save(entries().filterNot { it.belongsTo(reminderId) })

    @Synchronized
    fun acknowledge(ids: Set<String>) {
        val all = entries()
        val open = all.filterNot { it.id in ids }
        if (open.size != all.size) save(open)
    }

    @Synchronized
    fun clear() {
        file.delete()
    }

    private fun BridgeDone.belongsTo(reminderId: Long) = id.startsWith("$reminderId-")

    /** Write to a temporary file and rename, so a crash never leaves half a list. */
    private fun save(entries: List<BridgeDone>) {
        file.parentFile?.mkdirs()
        val temp = File(file.path + ".tmp")
        temp.writeText(BridgeCodec.encodeDone(entries))
        if (!temp.renameTo(file)) {
            temp.copyTo(file, overwrite = true)
            temp.delete()
        }
    }
}
