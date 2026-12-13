/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import android.net.Uri
import com.baba.callvault.data.recordings.DeleteLog
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.services.recording.aftercall.AfterCallDecision
import com.baba.callvault.system.interop.MetadataSidecar
import com.baba.callvault.system.storage.DriveCopyJournal
import com.baba.callvault.system.storage.StorageRouter
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrashRouteLines

/**
 * PART B owns this file. The one hook every whole-recording user delete (U1, U2, U3, U6, U8, U9) goes through: it applies the
 * dialog's answer and the "When I delete" setting, then calls either [RecordingTrash] or today's [RecordingDeleter]. U4, U5, U7
 * and U10 (single-copy and repair deletes) stay permanent and never come here.
 *
 * It never touches a document itself. Settings that cannot be read send the delete to the trash: the trash keeps everything, so it is
 * the answer that loses nothing (unknown means keep, BabApps #557). Every decision writes one always-on [TrashRouteLines] line.
 */
object TrashDeleteRouter {

    private const val TAG = "CV:TrashRoute"

    /** Which delete path a line is about (a code in the always-on lines). */
    enum class Path { LIBRARY, RETRY, AFTER_CALL, TIMEOUT }

    /** What a routed delete did. The screen shows [Deleted] exactly as today, and [Trashed] as "Moved to trash · Undo". */
    sealed interface Routed {
        data class Deleted(val outcome: RecordingDeleter.DeleteOutcome) : Routed
        /**
         * [created] are the exact entries this act put in the trash (name, kind, trashedAt), so an Undo restores those and never "the
         * newest entry of the name". Empty when they could not be read back: the Undo then restores nothing and says so.
         */
        data class Trashed(val outcome: TrashOutcome, val created: List<TrashKey> = emptyList()) : Routed
    }

    /**
     * The choice a delete runs with. Trash off: always PERMANENT. "Always trash"/"Always delete": that, whatever [dialogChoice].
     * "Ask each time": [dialogChoice], which must then be non-null (null throws IllegalArgumentException: a UI bug, never a guess).
     */
    fun choiceFor(dialogChoice: DeleteChoice?, settings: TrashSettings): DeleteChoice {
        if (!settings.isTrashOn) return DeleteChoice.PERMANENT
        return when (settings.deleteDefault()) {
            DeleteDefault.TRASH -> DeleteChoice.TRASH
            DeleteDefault.PERMANENT -> DeleteChoice.PERMANENT
            DeleteDefault.ASK -> requireNotNull(dialogChoice) { "\"Ask each time\" needs the dialog's answer" }
        }
    }

    /** Whether the delete dialog must ask (trash on AND "Ask each time"). Part C's dialog reads this to pick its layout. */
    fun mustAsk(settings: TrashSettings): Boolean = settings.isTrashOn && settings.deleteDefault() == DeleteDefault.ASK

    /** U1, U2, U3: whole recordings by name. */
    suspend fun deleteWhole(context: Context, items: List<RecordingItem>, choice: DeleteChoice, stillWanted: (() -> Boolean)? = null): Routed = offMain {
        logRouted(context, Path.LIBRARY, choice, items.size)
        if (choice == DeleteChoice.PERMANENT) return@offMain Routed.Deleted(seams.deleteWhole(context, items, stillWanted))
        if (items.isEmpty()) return@offMain Routed.Trashed(TrashOutcome.NOTHING)
        val names = items.map { it.displayName }.distinct()
        val (outcome, created) = keepingNewKeys(context, names) { trashSafely(context, names) { it.trash(items, stillWanted) } }
        afterTrash(context, Path.LIBRARY, outcome)
        withdrawHeld(context, outcome.trashed)
        return@offMain Routed.Trashed(outcome, created)
    }

    /**
     * Every routed act runs off the main thread and to its end (review H1): the trash, its journal lines, the queued-upload cancels
     * (blocking WorkManager reads) and the held-question withdraw, as the old delete did inside RecordingDeleter (#258). Leaving the
     * screen must not stop the steps after the trash.
     */
    private suspend fun <T> offMain(block: suspend () -> T): T =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.NonCancellable) { block() }

    /** U6: retry of the survivors, with the same choice the first tap made. */
    suspend fun retry(context: Context, survivors: List<Uri>, choice: DeleteChoice): Routed = offMain {
        logRouted(context, Path.RETRY, choice, survivors.size)
        if (choice == DeleteChoice.PERMANENT) return@offMain Routed.Deleted(seams.deleteCopies(context, survivors, true, null))
        // Only the copies that survived, each under its own name (never the whole name again: checklist 2, the narrow scope).
        val byName = LinkedHashMap<String, MutableList<Uri>>()
        val unnamed = ArrayList<Uri>()
        for (uri in survivors.distinct()) {
            val name = runCatchingSuspend { seams.nameOfCopy(context, uri) }.getOrNull()
            if (name == null) unnamed += uri else byName.getOrPut(name) { ArrayList() } += uri
        }
        if (unnamed.isNotEmpty()) record(context, SafeLine.of(TrashRouteLines.RETRY_NAME_UNKNOWN, Arg.count(unnamed.size)))
        var merged = TrashOutcome(emptyList(), emptyList(), unnamed.map { keptUnknown(context, it) }, failed = false)
        val (outcome, created) = keepingNewKeys(context, byName.keys.toList()) {
            for ((name, uris) in byName) merged = merged.plus(trashSafely(context, listOf(name)) { it.trashCopies(name, uris, hidesName = true, stillWanted = null) })
            merged
        }
        afterTrash(context, Path.RETRY, outcome)
        return@offMain Routed.Trashed(outcome, created)
    }

    /**
     * U8's result: whether the recording went ([gone]) and, when it went to the trash, the exact entries that act created
     * ([trashed]: their keys carry trashedAt), which the notification's Undo restores and nothing else. Empty after a permanent delete,
     * or when the entries could not be read back (the Undo then restores nothing and says so).
     */
    data class Explicit(val gone: Boolean, val trashed: List<TrashKey> = emptyList())

    /** U8: the after-call Delete answer. ASK and TRASH settings trash; PERMANENT deletes as today. */
    suspend fun afterCallExplicit(context: Context, item: RecordingItem, stillWanted: () -> Boolean): Explicit = offMain {
        val choice = afterCallChoice(context)
        logRouted(context, Path.AFTER_CALL, choice, 1)
        if (choice == DeleteChoice.PERMANENT) return@offMain Explicit(seams.deleteByName(context, item, stillWanted))
        val (outcome, created) = keepingNewKeys(context, listOf(item.displayName)) { trashSafely(context, listOf(item.displayName)) { it.trash(listOf(item), stillWanted) } }
        afterTrash(context, Path.AFTER_CALL, outcome)
        return@offMain Explicit(item.displayName in outcome.trashed, created)
    }

    /**
     * U9: the after-call timeout. Only [uris] (the phone copy, plus the Drive copies AfterCallTimeoutDrive proved ours), never by
     * name. [hidesName] false when a copy the timeout may not touch stays in the library. Trash on: [RecordingTrash.trashCopies];
     * trash off: today's per-URI deletes (the phone copy first with its pending record, a Drive copy only once the phone copy is gone
     * and with none, as AfterCallDecision's own timeout path does).
     */
    suspend fun afterCallTimeout(context: Context, displayName: String, uris: List<Uri>, hidesName: Boolean, stillWanted: () -> Boolean): Routed = offMain {
        val toTrash = timeoutGoesToTrash(context)
        logRouted(context, Path.TIMEOUT, if (toTrash) DeleteChoice.TRASH else DeleteChoice.PERMANENT, 1)
        if (!toTrash) return@offMain Routed.Deleted(timeoutDeletes(context, uris, stillWanted))
        record(context, SafeLine.of(TrashRouteLines.TIMEOUT_TRASH, Arg.count(uris.size), Arg.flag(hidesName)))
        val outcome = trashSafely(context, listOf(displayName)) { it.trashCopies(displayName, uris, hidesName, stillWanted) }
        afterTrash(context, Path.TIMEOUT, outcome)
        return@offMain Routed.Trashed(outcome)
    }

    /**
     * U8's choice: no second question in the pop-up. Trash off or "Always delete permanently": PERMANENT; "Ask each time" and
     * "Always trash": TRASH. Settings that cannot be read: TRASH (logged).
     */
    fun afterCallChoice(context: Context): DeleteChoice {
        val settings = settingsOrNull(context) ?: return DeleteChoice.TRASH
        return if (!settings.isTrashOn || settings.deleteDefault() == DeleteDefault.PERMANENT) DeleteChoice.PERMANENT else DeleteChoice.TRASH
    }

    /**
     * U6 for a surviving copy whose first choice is not known (review M3): the trash when it is on or its settings cannot be read
     * (the side that loses nothing), a delete only when the trash is off.
     */
    fun unknownRetryChoice(context: Context): DeleteChoice =
        if (settingsOrNull(context)?.isTrashOn == false) DeleteChoice.PERMANENT else DeleteChoice.TRASH

    /**
     * U9's choice (owner's pick, design §7 Q2): the trash whenever it is on. "When I delete" is about the user's own deletes; nobody
     * answered this call, and the trash is the only way back from a missed question. Unreadable settings: the trash (logged).
     */
    fun timeoutGoesToTrash(context: Context): Boolean = settingsOrNull(context)?.isTrashOn ?: true

    /** The settings, or null (logged always-on) when they cannot be read. */
    private fun settingsOrNull(context: Context): TrashSettings? = try {
        seams.settings(context).also { it.keepDays() }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Throwable) { // an Error too (a stub's NotImplementedError, a broken prefs file): unreadable, never a crash (review M8)
        record(context, SafeLine.of(TrashRouteLines.SETTINGS_UNREADABLE, Arg.cls(e)))
        null
    }

    private suspend fun timeoutDeletes(context: Context, uris: List<Uri>, stillWanted: () -> Boolean): RecordingDeleter.DeleteOutcome {
        val (drive, phone) = uris.partition { seams.isDriveCopy(context, it) }
        val first = seams.deleteCopies(context, phone, true, stillWanted)
        if (!first.isComplete || drive.isEmpty()) return first
        val second = seams.deleteCopies(context, drive, false, stillWanted)
        return RecordingDeleter.DeleteOutcome(first.deleted || second.deleted, second.survivors, second.failed, second.held)
    }

    /**
     * Runs [act] and returns the RECORDING entries of [names] that it added: the keys there after it and not before. A read that fails
     * either side gives no keys (logged): an Undo then restores nothing rather than guess (BabApps #557).
     */
    private suspend fun keepingNewKeys(context: Context, names: List<String>, act: suspend () -> TrashOutcome): Pair<TrashOutcome, List<TrashKey>> {
        val before = recordingKeysOrNull(context, names)
        val outcome = act()
        if (outcome.trashed.isEmpty()) return outcome to emptyList()
        val after = recordingKeysOrNull(context, outcome.trashed)
        if (before == null || after == null) return outcome to emptyList()
        return outcome to (after - before).toList()
    }

    private suspend fun recordingKeysOrNull(context: Context, names: List<String>): Set<TrashKey>? =
        runCatchingSuspend { names.flatMap { seams.recordingKeys(context, it) }.toSet() }.getOrElse {
            AppLogger.w(TAG, "The trash entries could not be read back: ${it.javaClass.simpleName}")
            null
        }

    /**
     * A trash call that throws is told by what it left (review M4). The trash journals each call MOVING before it drops the catalog
     * row, so a throw can come after a name was already hidden: the entries of [names] made since the act started are read back.
     * Those names count as trashed (the drain finishes a MOVING entry, and an Undo restores it); the others failed. When the read-back
     * fails too, nothing is claimed: failed, and said always-on.
     */
    private suspend fun trashSafely(context: Context, names: List<String>, act: suspend (RecordingTrash) -> TrashOutcome): TrashOutcome {
        val before = recordingKeysOrNull(context, names)
        return runCatchingSuspend { act(seams.trash(context)) }.getOrElse { e ->
            val after = if (before == null) null else recordingKeysOrNull(context, names)
            val halfDone = if (after == null) null else (after - before.orEmpty()).map { it.displayName }.distinct()
            if (halfDone == null) record(context, SafeLine.of(TrashRouteLines.TRASH_THREW_UNREAD, Arg.cls(e), Arg.count(names.size)))
            else record(context, SafeLine.of(TrashRouteLines.TRASH_THREW, Arg.cls(e), Arg.count(names.size), Arg.count(halfDone.size)))
            val done = halfDone.orEmpty()
            TrashOutcome(done, emptyList(), emptyList(), failed = done.size < names.distinct().size)
        }
    }

    /** The always-on result line, and the queued uploads of every trashed call cancelled (F7: a running one is the copy worker's). */
    private fun afterTrash(context: Context, path: Path, outcome: TrashOutcome) {
        record(
            context,
            SafeLine.of(
                TrashRouteLines.TRASH_RESULT, Arg.code(path), Arg.count(outcome.trashed.size), Arg.count(outcome.markedInPlace.size),
                Arg.count(outcome.survivors.size), Arg.flag(outcome.failed),
            ),
        )
        var cancelled = 0
        var cancelFailed = 0
        var failure: Throwable? = null
        outcome.trashed.forEach { name ->
            listOf(name, MetadataSidecar.sidecarNameFor(name)).forEach { which ->
                // Review M5: a cancel that throws is counted and said; the upload may still run, and its landed copy goes to the trash
                // entry through TrashStampGate, never to the library.
                runCatching { seams.cancelCopy(context, which) }
                    .onSuccess { if (it) cancelled++ }
                    .onFailure { cancelFailed++; failure = it }
            }
        }
        if (cancelled > 0) record(context, SafeLine.of(TrashRouteLines.UPLOADS_CANCELLED, Arg.count(cancelled)))
        failure?.let { record(context, SafeLine.of(TrashRouteLines.UPLOAD_CANCEL_FAILED, Arg.count(cancelFailed), Arg.cls(it))) }
    }

    /** A held call moved to the trash from the library: its question is withdrawn, so its 24-hour check never acts on a trashed call. */
    private fun withdrawHeld(context: Context, names: List<String>) {
        if (names.isEmpty()) return
        val withdrawn = runCatching { seams.withdrawHeld(context, names) }
            .onFailure { AppLogger.w(TAG, "Could not withdraw the questions of trashed calls: ${it.javaClass.simpleName}") }
            .getOrDefault(0)
        if (withdrawn > 0) record(context, SafeLine.of(TrashRouteLines.HELD_WITHDRAWN, Arg.count(withdrawn)))
    }

    private fun keptUnknown(context: Context, uri: Uri): RecordingDeleter.CopyPlace {
        val kind = if (runCatching { seams.isDriveCopy(context, uri) }.getOrDefault(false)) RecordingDeleter.CopyKind.DRIVE else RecordingDeleter.CopyKind.DEVICE
        return RecordingDeleter.CopyPlace(kind, uri, unknown = true)
    }

    private fun TrashOutcome.plus(other: TrashOutcome) = TrashOutcome(
        trashed = trashed + other.trashed,
        markedInPlace = markedInPlace + other.markedInPlace,
        survivors = survivors + other.survivors,
        failed = failed || other.failed,
        held = held + other.held,
    )

    private fun logRouted(context: Context, path: Path, choice: DeleteChoice, count: Int) =
        record(context, SafeLine.of(TrashRouteLines.ROUTED, Arg.code(path), Arg.code(choice), Arg.count(count)))

    private fun record(context: Context, line: SafeLine) {
        AppLogger.i(TAG, line.render())
        runCatching { DriveCopyJournal.record(context, line) }
    }

    /**
     * The name a surviving copy belongs to: its catalog row, else the trash entry that holds it (a half-done trash drops the row).
     * Null when neither knows: the copy is kept and said so.
     */
    private suspend fun nameOfCopy(context: Context, uri: Uri): String? {
        RecordingDatabase.get(context).recordingDao().findByUri(uri.toString())?.let { return it.displayName }
        if (!TranscriptDatabase.exists(context)) return null
        val key = RecordingDeleter.keyOf(uri)
        val entries = TranscriptDatabase.getOrNull(context)?.trashDao()?.all() ?: return null
        return entries.firstOrNull { e ->
            e.kind == TrashKind.RECORDING && listOfNotNull(e.origLocalUri, e.trashLocalUri, e.driveUri).any { RecordingDeleter.keyOf(Uri.parse(it)) == key }
        }?.displayName
    }

    /** What the router calls. Replaced whole by a test; [Seams.APP] in the app. */
    internal class Seams(
        val settings: (Context) -> TrashSettings = { PreferencesTrashSettings(it.applicationContext) },
        val trash: (Context) -> RecordingTrash = { RecordingTrash.get(it) },
        val deleteWhole: suspend (Context, List<RecordingItem>, (() -> Boolean)?) -> RecordingDeleter.DeleteOutcome =
            { c, items, wanted -> RecordingDeleter.deleteRecordings(c, items, wanted) },
        val deleteCopies: suspend (Context, List<Uri>, Boolean, (() -> Boolean)?) -> RecordingDeleter.DeleteOutcome =
            { c, uris, pending, wanted -> RecordingDeleter.deleteCopies(c, uris, pending, wanted) },
        val deleteByName: suspend (Context, RecordingItem, () -> Boolean) -> Boolean =
            { c, item, wanted -> RecordingsRepository.deleteRecording(c, item, wanted) },
        val nameOfCopy: suspend (Context, Uri) -> String? = { c, uri -> TrashDeleteRouter.nameOfCopy(c, uri) },
        val isDriveCopy: (Context, Uri) -> Boolean = { c, uri -> RecordingsRepository.copyLabelOf(c, uri) == DeleteLog.DRIVE },
        val cancelCopy: (Context, String) -> Boolean = { c, name -> StorageRouter.cancelCopyIfNotStarted(c, name) },
        val withdrawHeld: (Context, Collection<String>) -> Int = { c, names -> AfterCallDecision.withdrawTrashed(c, names) },
        val recordingKeys: suspend (Context, String) -> List<TrashKey> = { c, name ->
            RoomTrashStore(TranscriptDatabase.get(c)).entriesFor(name).filter { it.kind == TrashKind.RECORDING }.map { it.key() }
        },
    ) {
        companion object {
            val APP = Seams()
        }
    }

    @androidx.annotation.VisibleForTesting
    @Volatile internal var seams: Seams = Seams.APP
}
