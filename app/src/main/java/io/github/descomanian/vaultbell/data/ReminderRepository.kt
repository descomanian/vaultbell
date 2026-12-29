package io.github.descomanian.vaultbell.data

import android.net.Uri
import io.github.descomanian.vaultbell.alarm.Notifications
import io.github.descomanian.vaultbell.alarm.ReminderAlarms
import io.github.descomanian.vaultbell.alarm.ReminderPlan
import io.github.descomanian.vaultbell.data.db.FileStateEntity
import io.github.descomanian.vaultbell.data.db.ReminderDao
import io.github.descomanian.vaultbell.data.db.ReminderEntity
import io.github.descomanian.vaultbell.data.db.anchorOrDue
import io.github.descomanian.vaultbell.data.db.isProperty
import io.github.descomanian.vaultbell.data.db.isSeries
import io.github.descomanian.vaultbell.data.db.rule
import io.github.descomanian.vaultbell.data.db.triggerAt
import io.github.descomanian.vaultbell.data.settings.AppSettings
import io.github.descomanian.vaultbell.data.settings.SettingsRepository
import io.github.descomanian.vaultbell.parser.BridgeCodec
import io.github.descomanian.vaultbell.parser.ParsedReminder
import io.github.descomanian.vaultbell.parser.Recurrence
import io.github.descomanian.vaultbell.parser.ReminderParser
import io.github.descomanian.vaultbell.parser.RepeatMarkers
import io.github.descomanian.vaultbell.parser.TaskLineEditor
import io.github.descomanian.vaultbell.scheduler.ScheduleMode
import io.github.descomanian.vaultbell.vault.ScanFilter
import io.github.descomanian.vaultbell.vault.VaultAccess
import io.github.descomanian.vaultbell.vault.WriteOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface ScanOutcome {
    data class Success(val files: Int, val changedFiles: Int, val reminders: Int, val exactAlarms: Boolean) : ScanOutcome

    data object NoVault : ScanOutcome

    data object PermissionLost : ScanOutcome

    /** Handover folder without a complete file from the Obsidian plugin. The index is kept as it was. */
    data object BridgeNotReady : ScanOutcome

    data class Failed(val message: String) : ScanOutcome
}

/** Result of marking a reminder done, so the UI can offer Undo when nothing was written. */
enum class DoneResult {
    LOCAL_ONLY,
    WRITTEN_TO_FILE,

    /** Vault in Obsidian's app storage: handed over, the plugin checks the task off the next time Obsidian is open. */
    QUEUED_FOR_OBSIDIAN,
    CONFLICT_NOT_WRITTEN,
    NOT_UTF8,
    WRITE_FAILED,

    /** Series with a supported rule: next instance in the index, entry in the repeat log, note unchanged. */
    NEXT_INSTANCE,

    /** Repeating task with a rule Vaultbell cannot compute (`🔁 every 2 weeks`): done in the app, logged, note unchanged. */
    REPEATING_LOGGED
}

/**
 * Single source of truth: keeps the Room index in sync with the vault and the alarms in sync with the index.
 */
@Suppress("LongParameterList") // Wired by hand in AppContainer.
class ReminderRepository(
    private val dao: ReminderDao,
    private val settings: SettingsRepository,
    private val vault: VaultAccess,
    private val alarms: ReminderAlarms,
    private val notifications: Notifications,
    /** Completed dates of repeating tasks; they are never written back. */
    private val repeatLog: RepeatLog,
    /** Completed tasks waiting for the Obsidian plugin; only used for handover folders. */
    private val bridgeOutbox: BridgeOutbox,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Called after the index changed (scan, done, snooze), e.g. to refresh the home screen widget. */
    private val onChanged: suspend () -> Unit = {}
) {
    private val scanMutex = Mutex()
    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    val activeReminders: Flow<List<Reminder>> = dao.observeActive().map { list -> list.map { it.toModel() } }
    val activeCount: Flow<Int> = dao.observeActiveCount()

    fun observe(id: Long): Flow<Reminder?> = dao.observe(id).map { it?.takeUnless { e -> e.completedLocally }?.toModel() }

    suspend fun scan(force: Boolean = false): ScanOutcome =
        scanMutex.withLock {
            withContext(Dispatchers.IO) {
                _scanning.value = true
                try {
                    doScan(force).also { onChanged() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SecurityException) {
                    recordScan(error = "permission")
                    ScanOutcome.PermissionLost
                } catch (e: Exception) {
                    recordScan(error = e.message ?: e.javaClass.simpleName)
                    ScanOutcome.Failed(e.message ?: e.javaClass.simpleName)
                } finally {
                    _scanning.value = false
                    withContext(NonCancellable) { armScanHeartbeat() }
                }
            }
        }

    private suspend fun doScan(forceRequested: Boolean): ScanOutcome {
        val s = settings.current()
        val tree = s.vaultUri?.let(Uri::parse) ?: return ScanOutcome.NoVault
        if (!vault.hasReadPermission(tree)) {
            recordScan(error = "permission")
            return ScanOutcome.PermissionLost
        }
        val force = forceRequested || s.lastParserSignature != s.parserSignature
        val parser = ReminderParser(s.parserOptions)
        val notes = if (s.vaultBridge) bridgeNotes(tree, s) else vaultNotes(tree, s)
        if (notes == null) {
            // Obsidian may be writing right now or the plugin is gone: keep every reminder and its alarm.
            refreshAlarms(s)
            recordScan(error = AppSettings.ERROR_BRIDGE)
            return ScanOutcome.BridgeNotReady
        }
        val known = dao.files().associateBy { it.uri }
        val seen = HashSet<String>(notes.size)
        var changed = 0

        for (note in notes) {
            seen += note.uri
            if (!force && known[note.uri]?.lastModified == note.version) continue
            val content = note.read() ?: continue
            val name = note.relativePath.substringAfterLast('/').removeSuffix(".md")
            syncFile(note, parser.parse(content, noteName = name), s)
            dao.upsertFile(FileStateEntity(note.uri, note.relativePath, note.version))
            changed++
        }

        val removed = known.keys - seen
        if (removed.isNotEmpty()) {
            for (uri in removed) dao.forFile(uri).forEach { alarms.cancel(it.id) }
            dao.deleteForFiles(removed.toList())
            dao.deleteFiles(removed.toList())
        }

        val active = refreshAlarms(s)
        settings.update { it.copy(lastScanAt = clock(), lastScanError = null, lastParserSignature = it.parserSignature) }
        return ScanOutcome.Success(notes.size, changed, active, alarms.canScheduleExact())
    }

    /** Rolls series and arms reminders that moved into the window (see ReminderAlarms.ARM_WINDOW_DAYS). Returns the active count. */
    private suspend fun refreshAlarms(s: AppSettings): Int {
        rollSeries(s)
        val active = dao.allActive()
        val now = clock()
        active.forEach { alarms.ensureArmed(it, s, now) }
        return active.size
    }

    /** A note to index, either a file in the vault or an entry of the handover file. */
    private class SourceNote(
        val uri: String,
        val relativePath: String,
        /** File time or fingerprint; unchanged means the note is not parsed again. */
        val version: Long,
        /** Null if the note cannot be read right now. */
        val read: () -> String?
    )

    private fun vaultNotes(
        tree: Uri,
        s: AppSettings
    ): List<SourceNote> =
        vault.listMarkdownFiles(tree, ScanFilter(s.includeFolders, s.excludeFolders)).map { file ->
            SourceNote(file.documentUri.toString(), file.relativePath, file.lastModified) {
                runCatching { vault.readText(file.documentUri) }.getOrNull()
            }
        }

    /** Reads the export of the Obsidian plugin, or null if it is missing or incomplete. Drops completed tasks it has confirmed. */
    private suspend fun bridgeNotes(
        tree: Uri,
        s: AppSettings
    ): List<SourceNote>? {
        val export = vault.readRootFile(tree, BridgeCodec.TASKS_FILE)?.let(BridgeCodec::decodeTasks) ?: return null
        bridgeOutbox.acknowledge(export.acknowledged)
        // Also repairs the copy in the folder if it was deleted. A failure is retried with the next scan.
        writeBridgeDone(tree)
        settings.update { it.copy(bridgeExportedAt = export.exportedAt) }
        val filter = ScanFilter(s.includeFolders, s.excludeFolders)
        return export.notes
            .filter { filter.acceptsFile(it.path) }
            .map { note -> SourceNote(BRIDGE_SCHEME + note.path, note.path, note.fingerprint()) { note.toContent() } }
    }

    private fun writeBridgeDone(tree: Uri): Boolean =
        runCatching { vault.writeRootFile(tree, BridgeCodec.DONE_FILE, BridgeCodec.encodeDone(bridgeOutbox.entries())) }.isSuccess

    /**
     * Diff by line hash: unchanged lines keep their id (and snooze/done state), edits become new entries.
     * Series keep their current instance in the index as long as anchor and rule stay the same.
     */
    private suspend fun syncFile(
        file: SourceNote,
        parsed: List<ParsedReminder>,
        s: AppSettings
    ) {
        val uri = file.uri
        val existing = dao.forFile(uri)
        val pool = existing.groupBy { it.lineHash }.mapValues { it.value.toMutableList() }.toMutableMap()
        val keep = HashSet<Long>()
        val now = clock()

        for (p in parsed) {
            val match = pool[p.lineHash]?.removeFirstOrNull()
            if (match != null) {
                keep += match.id
                updateMatch(match, p, file, s, now)
            } else {
                val anchorAt = p.dateTime.toEpochMillis()
                val entity =
                    ReminderEntity(
                        fileUri = uri,
                        relativePath = file.relativePath,
                        lineNumber = p.lineNumber,
                        title = p.title,
                        rawLine = p.rawLine,
                        lineHash = p.lineHash,
                        dueAt = dueFor(p, anchorAt, stored = null, lastDone = null, now = now),
                        hasExplicitTime = p.hasExplicitTime,
                        format = p.format.name,
                        source = p.source.name,
                        recurrence = p.recurrence?.name,
                        anchorAt = anchorAt
                    )
                val id = dao.insert(entity)
                alarms.schedule(entity.copy(id = id), s, now)
            }
        }

        val gone = existing.filter { it.id !in keep }
        if (gone.isNotEmpty()) {
            gone.forEach {
                alarms.cancel(it.id)
                notifications.cancel(it.id)
            }
            dao.delete(gone.map { it.id })
        }
    }

    private suspend fun updateMatch(
        match: ReminderEntity,
        p: ParsedReminder,
        file: SourceNote,
        s: AppSettings,
        now: Long
    ) {
        val anchorAt = p.dateTime.toEpochMillis()
        val rule = p.recurrence?.name
        val sameSeries = match.anchorOrDue == anchorAt && match.recurrence == rule
        val dueAt = dueFor(p, anchorAt, stored = match.dueAt.takeIf { sameSeries }, lastDone = match.doneInstanceAt, now = now)
        val dueChanged = match.dueAt != dueAt
        val updated =
            match.copy(
                relativePath = file.relativePath,
                lineNumber = p.lineNumber,
                title = p.title,
                dueAt = dueAt,
                hasExplicitTime = p.hasExplicitTime,
                format = p.format.name,
                source = p.source.name,
                recurrence = rule,
                anchorAt = anchorAt,
                snoozedUntil = if (dueChanged) null else match.snoozedUntil,
                firedAt = if (dueChanged) null else match.firedAt,
                planFiredAt = if (dueChanged) null else match.planFiredAt
            )
        if (updated != match) dao.update(updated)
        if (dueChanged) alarms.schedule(updated, s, now)
    }

    /** One-off: the date from the note. Series: the current instance (see [Series.currentInstance]). */
    private fun dueFor(
        p: ParsedReminder,
        anchorAt: Long,
        stored: Long?,
        lastDone: Long?,
        now: Long
    ): Long {
        val rule = p.recurrence ?: return anchorAt
        return Series
            .currentInstance(rule, p.dateTime, stored?.toLocalDateTime(), lastDone?.toLocalDateTime(), now.toLocalDateTime())
            .toEpochMillis()
    }

    /**
     * Moves series whose instance lies before today to the current instance (missed instances are not caught up).
     * Runs after every scan and on reschedule, because unchanged files are not parsed again.
     */
    private suspend fun rollSeries(s: AppSettings) {
        val now = clock()
        dao
            .allActive()
            .filter { it.isSeries && (it.snoozedUntil ?: 0L) <= now }
            .forEach { e ->
                val rule = e.rule() ?: return@forEach
                val due =
                    Series
                        .currentInstance(
                            rule,
                            e.anchorOrDue.toLocalDateTime(),
                            e.dueAt.toLocalDateTime(),
                            e.doneInstanceAt?.toLocalDateTime(),
                            now.toLocalDateTime()
                        ).toEpochMillis()
                if (due != e.dueAt) {
                    val rolled = e.copy(dueAt = due, snoozedUntil = null, firedAt = null, planFiredAt = null)
                    dao.update(rolled)
                    alarms.schedule(rolled, s, now)
                }
            }
    }

    private suspend fun recordScan(error: String?) {
        settings.update { it.copy(lastScanAt = clock(), lastScanError = error) }
    }

    /** Re-arms every active alarm (boot, permission change, settings change). */
    suspend fun rescheduleAll(): ScheduleMode? =
        withContext(Dispatchers.IO) {
            val s = settings.current()
            rollSeries(s)
            val now = clock()
            var mode: ScheduleMode? = null
            dao.allActive().forEach { e -> alarms.schedule(e, s, now)?.let { mode = it } }
            armScanHeartbeat()
            mode
        }

    /** Next background scan, independent of WorkManager (survives Doze and OEM battery savers better). */
    private suspend fun armScanHeartbeat() {
        val s = settings.current()
        if (s.vaultUri == null || !s.onboardingDone) {
            alarms.cancelScanHeartbeat()
        } else {
            alarms.scheduleScanHeartbeat(clock() + s.scanIntervalMinutes * MINUTE)
        }
    }

    /** Drops the index, e.g. after switching to another vault. */
    suspend fun clearIndex() =
        withContext<Unit>(Dispatchers.IO) {
            dao.allActive().forEach {
                alarms.cancel(it.id)
                notifications.cancel(it.id)
            }
            dao.clearReminders()
            dao.clearFiles()
            bridgeOutbox.clear()
        }

    suspend fun markDone(id: Long): DoneResult? =
        withContext(Dispatchers.IO) {
            val e = dao.get(id) ?: return@withContext null
            alarms.cancel(id)
            notifications.cancel(id)
            val rule = e.rule()
            val result =
                when {
                    rule != null -> {
                        // Series: only this instance is done, the note is never changed.
                        repeatLog.record(e, rule.name.lowercase())
                        advanceSeries(e, rule)
                        DoneResult.NEXT_INSTANCE
                    }
                    e.isRepeatingTask -> {
                        // Repeat rule Vaultbell cannot compute: checking it off would end the series in Obsidian.
                        repeatLog.record(e, rule = null)
                        dao.update(e.copy(completedLocally = true))
                        DoneResult.REPEATING_LOGGED
                    }
                    else -> {
                        // Only one-time task lines are ever written back.
                        val s = settings.current()
                        val written =
                            when {
                                !s.writeDoneToFile || e.isProperty -> DoneResult.LOCAL_ONLY
                                s.vaultBridge -> queueDone(e, s)
                                else -> writeDone(e)
                            }
                        dao.update(e.copy(completedLocally = true))
                        written
                    }
                }
            onChanged()
            result
        }

    private suspend fun advanceSeries(
        e: ReminderEntity,
        rule: Recurrence
    ) {
        val now = clock()
        val next =
            Series
                .nextAfterDone(rule, e.anchorOrDue.toLocalDateTime(), e.dueAt.toLocalDateTime(), now.toLocalDateTime())
                .toEpochMillis()
        val advanced = e.copy(dueAt = next, doneInstanceAt = e.dueAt, snoozedUntil = null, firedAt = null, planFiredAt = null)
        dao.update(advanced)
        alarms.schedule(advanced, settings.current(), now)
    }

    /** The entry is safe in the outbox even if the folder is not writable right now; the next scan copies it again. */
    private fun queueDone(
        e: ReminderEntity,
        s: AppSettings
    ): DoneResult {
        bridgeOutbox.add(e)
        s.vaultUri?.let { writeBridgeDone(Uri.parse(it)) }
        return DoneResult.QUEUED_FOR_OBSIDIAN
    }

    /**
     * Strict write-back (B2): only valid UTF-8, only the indexed line, original line endings,
     * verified by reading back and restored on mismatch.
     */
    private fun writeDone(e: ReminderEntity): DoneResult {
        val uri = Uri.parse(e.fileUri)
        return try {
            val original = vault.readBytes(uri)
            when (val edit = TaskLineEditor.markDoneInFile(original, e.lineNumber, e.lineHash)) {
                is TaskLineEditor.FileEditResult.Edited ->
                    if (vault.replaceVerified(uri, original, edit.bytes) == WriteOutcome.WRITTEN) {
                        DoneResult.WRITTEN_TO_FILE
                    } else {
                        DoneResult.WRITE_FAILED
                    }
                is TaskLineEditor.FileEditResult.Rejected ->
                    // Repeating is a second guard (the editor refuses repeating lines itself); nothing was written.
                    if (edit.reason == TaskLineEditor.EditResult.NotUtf8) DoneResult.NOT_UTF8 else DoneResult.CONFLICT_NOT_WRITTEN
            }
        } catch (ex: Exception) {
            DoneResult.CONFLICT_NOT_WRITTEN
        }
    }

    suspend fun undoDone(id: Long) =
        withContext<Unit>(Dispatchers.IO) {
            val e = dao.get(id) ?: return@withContext
            repeatLog.undo(id)
            val s = settings.current()
            if (s.vaultBridge) {
                bridgeOutbox.remove(id)
                s.vaultUri?.let { writeBridgeDone(Uri.parse(it)) }
            }
            val previous = e.doneInstanceAt
            val restored =
                if (e.isSeries && previous != null) {
                    e.copy(dueAt = previous, doneInstanceAt = null, snoozedUntil = null, firedAt = null, planFiredAt = null)
                } else {
                    e.copy(completedLocally = false)
                }
            dao.update(restored)
            alarms.schedule(restored, s, clock())
            onChanged()
        }

    suspend fun snooze(
        id: Long,
        minutes: Int
    ) = withContext<Unit>(Dispatchers.IO) {
        val e = dao.get(id) ?: return@withContext
        notifications.cancel(id)
        val snoozed = e.copy(snoozedUntil = clock() + minutes * MINUTE, firedAt = null)
        dao.update(snoozed)
        alarms.schedule(snoozed, settings.current(), clock())
        onChanged()
    }

    /** Called by the alarm receiver. */
    suspend fun onAlarmFired(
        id: Long,
        kind: Int,
        repeatCount: Int
    ) = withContext<Unit>(Dispatchers.IO) {
        val e = dao.get(id) ?: return@withContext
        if (e.completedLocally) return@withContext
        val now = clock()
        val s = settings.current()
        if (kind == ReminderAlarms.KIND_PLAN) {
            onPlanFired(e, s, now)
            return@withContext
        }
        // Stale alarm (time changed after scheduling): the new alarm is already armed.
        if (kind == ReminderAlarms.KIND_MAIN && e.triggerAt > now + MINUTE) return@withContext
        alarms.cancelPlan(id)
        notifications.show(e, kind, s)
        dao.update(e.copy(firedAt = now))
        if (s.repeatIfIgnored && repeatCount < ReminderAlarms.MAX_REPEATS) {
            alarms.scheduleRepeat(id, now + ReminderAlarms.REPEAT_INTERVAL_MINUTES * MINUTE, repeatCount + 1)
        }
    }

    /**
     * Chain scheduling: shows the plan point that is due now (the latest one if several were missed, e.g. phone off)
     * and arms the next one. Missed points are never shown late in a row.
     */
    private suspend fun onPlanFired(
        e: ReminderEntity,
        s: AppSettings,
        now: Long
    ) {
        val firedUpTo = e.planFiredAt ?: 0L
        val point =
            ReminderPlan
                .points(e.dueAt.toLocalDateTime(), e.hasExplicitTime, s.planSettings)
                .map { it.toEpochMillis() }
                .lastOrNull { it in (firedUpTo + 1)..(now + MINUTE) }
        val current =
            if (point != null && e.snoozedUntil == null && e.dueAt > now) {
                notifications.show(e, ReminderAlarms.KIND_PLAN, s, minutesLeft = ((e.dueAt - now + MINUTE / 2) / MINUTE).toInt())
                e.copy(planFiredAt = point).also { dao.update(it) }
            } else {
                e
            }
        alarms.scheduleNextPlan(current, s, now)
    }

    /** User swiped the notification away, opened it, snoozed or completed it: stop nagging for this instance. */
    suspend fun onNotificationHandled(id: Long) =
        withContext<Unit>(Dispatchers.IO) {
            alarms.cancelRepeat(id)
            alarms.cancelPlan(id)
            // Marks every plan point up to the due time as handled; the main alarm stays armed.
            dao.get(id)?.let { e -> dao.update(e.copy(planFiredAt = e.dueAt)) }
        }

    /** Next active reminders by effective time (overdue first), for the widget. */
    suspend fun upcoming(limit: Int): List<Reminder> =
        withContext(Dispatchers.IO) {
            dao.allActive().sortedBy { it.triggerAt }.take(limit).map { it.toModel() }
        }

    suspend fun get(id: Long): ReminderEntity? = withContext(Dispatchers.IO) { dao.get(id) }

    private companion object {
        const val MINUTE = 60_000L

        /** Index key of notes from a handover folder; they have no document of their own. */
        const val BRIDGE_SCHEME = "bridge:"
    }
}

/** A task line with any repeat marker, also rules Vaultbell cannot compute. Never written back (see [RepeatMarkers]). */
private val ReminderEntity.isRepeatingTask: Boolean get() = !isProperty && RepeatMarkers.isRepeating(rawLine)
