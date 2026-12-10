/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.aftercall

import com.baba.callvault.data.isAfterCallBackupWhileWaiting
import com.baba.callvault.data.getAfterCallUnansweredHours
import android.app.KeyguardManager
import android.content.Context
import android.net.Uri
import android.provider.Settings
import androidx.documentfile.provider.DocumentFile
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.trash.TrashDeleteRouter
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.interop.MetadataSidecar
import com.baba.callvault.system.storage.StorageRouter
import com.baba.callvault.transcription.TranscriptionScheduler
import com.baba.callvault.ui.screens.AfterCallOverlay
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.runCatchingSuspend
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * What each keep-or-delete answer does. Plain functions on an object, so a receiver, a worker and (later) the
 * pop-up can all call them without a ViewModel.
 *
 * While a recording is held it is catalogued and playable but has no Drive copy and no automatic transcript:
 * [keep] is what finally runs those hand-offs, exactly as the call-end path would have. Answers are made
 * idempotent by [AfterCallDecisions.release], which hands the held entry to one caller only — a second answer
 * (from the pop-up, or the 24-hour check) finds nothing and only tidies up.
 */
object AfterCallDecision {

    private const val TAG = "CV:AfterCall"

    /**
     * Called by both finalize paths: holds the recording when the user asked to be asked AND the question can
     * be shown, and schedules its 24-hour check at once, so a hold is never left without a way out even if
     * everything after this throws. Returns false — keep it as in Keep mode — otherwise.
     */
    fun tryHold(context: Context, displayName: String, uri: Uri, mimeType: String, isVoip: Boolean): Boolean {
        if (!AfterCallPolicy.shouldAsk(AppPreferences(context).getAfterCallMode())) return false
        if (!AfterCallNotifier.canAsk(context)) {
            AppLogger.w(TAG, "Asked to ask after calls, but notifications are off or blocked; keeping the recording")
            return false
        }
        val held = AfterCallDecisions.hold(context, displayName, uri, mimeType, isVoip) ?: return false
        val effective = effectiveChoice(context)
        // Keep asking has no check: the call is backed up (backup ON is its precondition) and waits for the user.
        if (effective.choice != AppPreferences.AfterCallUnanswered.WAIT) {
            AfterCallWork.scheduleUnansweredCheck(context, displayName, effective.delayMs, replace = true)
        }
        AppLogger.i(TAG, "Held a ${if (held.isVoip) "VoIP" else "carrier"} recording for keep-or-delete")
        return true
    }

    /** The setting as every reader must see it (see [AfterCallPolicy.effectiveChoice]). */
    fun effectiveChoice(context: Context): AfterCallPolicy.Effective {
        val prefs = AppPreferences(context)
        return AfterCallPolicy.effectiveChoice(prefs.getAfterCallUnanswered(), prefs.getAfterCallUnansweredHours(), prefs.isAfterCallBackupWhileWaiting())
    }

    /** Whether a held call is backed up at call end: Ask is on and "Back up waiting calls right away" is on (BabApps #548). */
    fun backsUpWhileHeld(context: Context): Boolean = AppPreferences(context).isAfterCallBackupWhileWaiting()

    /**
     * The Drive route at call end for a recording the finalize path just catalogued. A held call is routed only when backup is on, and
     * the entry then records that a copy is queued; transcription is never part of it. A call that is not held routes as always.
     * Returns whether a copy was queued.
     */
    fun routeAtCallEnd(context: Context, uri: Uri, displayName: String, mimeType: String, isHeld: Boolean): Boolean {
        if (!isHeld) {
            StorageRouter.route(context, uri, displayName, mimeType)
            return false
        }
        if (!backsUpWhileHeld(context)) return false
        val queued = runCatching { StorageRouter.routeCopy(context, uri, displayName, mimeType, fromCatchUp = false) }
            .onFailure { AppLogger.w(TAG, "Could not route a held recording at call end: ${it.javaClass.simpleName}") }
            .getOrDefault(false)
        if (queued) AfterCallDecisions.setDriveRouted(context, displayName, routed = true)
        CallEndLog.record(context, SafeLine.of(CallLines.AFTERCALL_ROUTED_AT_END, Arg.recording(displayName), Arg.flag(queued)))
        return queued
    }

    /**
     * Asks about a held recording at call end. Called once its catalog row exists, so Keep never races it.
     *
     * Asks the way the user chose. Pop-up (when chosen and Android allows it) shows the pop-up alone; the
     * notification asks instead when the pop-up cannot be drawn (phone locked, no permission, window refused) or
     * is closed unanswered (see [askByNotification]), so a call is never left without its question. Only this
     * call-end path opens the pop-up: startup and Undo re-post the notification alone, since a window appearing
     * out of nowhere long after the call would be a surprise.
     *
     * Changed 2026-11-07 at the maintainer's request: it used to post the notification as well, every time.
     */
    fun ask(context: Context, displayName: String) {
        val held = runCatching { AfterCallDecisions.peek(context, displayName) }
            .onFailure { AppLogger.w(TAG, "Could not read the held recording to ask about: ${it.message}") }
            .getOrNull() ?: return
        // While the waiting-calls list is up in front of the user, the call-end overlay stays away; the question goes to the notification below.
        if (!com.baba.callvault.ui.screens.AfterCallWaitingState.isOpen && shouldPopUp(context)) {
            val opened = runCatching { popUpOpener(context) }
                .onFailure { AppLogger.w(TAG, "Could not open the keep-or-delete pop-up; asking by notification: ${it.message}") }
                .isSuccess
            if (opened) return
        }
        runCatching { AfterCallNotifier.postQuestion(context, held) }
            .onFailure { AppLogger.w(TAG, "Could not ask keep-or-delete: ${it.message}") }
    }

    /**
     * The pop-up could not be drawn or was closed without an answer: every question still waiting (not swiped
     * away, no Delete tapped) is asked in the notification shade instead.
     */
    fun askByNotification(context: Context) {
        AfterCallDecisions.all(context)
            .filter { AfterCallPolicy.shouldRepostQuestion(it.deleteRequested, it.dismissed) }
            .forEach { held ->
                runCatching { repostIfStillWaiting(context, held) }
                    .onFailure { AppLogger.w(TAG, "Could not ask keep-or-delete by notification: ${it.message}") }
            }
    }

    /**
     * Posts [snapshot]'s question from a snapshot that may be old (startup, the pop-up closing): the text is
     * built first, outside the store lock, and the post happens only if the entry still waits at that moment,
     * so an answer given meanwhile is not followed by the same question coming back (C176).
     */
    private fun repostIfStillWaiting(context: Context, snapshot: AfterCallDecisions.Held) {
        val notify = AfterCallNotifier.prepareQuestion(context, snapshot)
        val posted = AfterCallDecisions.postIfStillWaiting(context, snapshot.displayName) { notify() }
        if (!posted) AppLogger.i(TAG, "A held recording's question was answered meanwhile; not asking again")
    }

    /** Opens the pop-up window. A seam so tests can see the call without drawing an overlay. */
    @androidx.annotation.VisibleForTesting
    internal var popUpOpener: (Context) -> Unit = { AfterCallOverlay.show(it) }

    private fun shouldPopUp(context: Context): Boolean = AfterCallPolicy.shouldPopUp(
        style = AppPreferences(context).getAfterCallAskStyle(),
        canDrawOverlays = Settings.canDrawOverlays(context),
        keyguardLocked = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked ?: true,
    )

    /** What a Keep tap came to: it ran, nothing was waiting, or the unanswered timeout got there first (the screen says so). */
    enum class KeepResult { KEPT, NOTHING_WAITING, ALREADY_DELETED_BY_TIMEOUT }

    /** Keep: end the wait and run the held Drive copy, details-file copy and transcription. */
    fun keep(context: Context, displayName: String): Boolean = keepResult(context, displayName) == KeepResult.KEPT

    /** [keep] for a tap: a Keep that lost to the timeout says so on screen, so the user is never left guessing why the call is gone. */
    fun keepAndTell(context: Context, displayName: String): Boolean {
        val result = keepResult(context, displayName)
        if (result == KeepResult.ALREADY_DELETED_BY_TIMEOUT) toast(context, com.baba.callvault.R.string.after_call_already_deleted_by_timeout)
        return result == KeepResult.KEPT
    }

    internal fun toast(context: Context, text: Int) {
        val app = context.applicationContext
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(app, text, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    /**
     * [keep], telling a late answer what happened. Either the Keep wins the per-call claim (nothing is deleted), or it arrives while
     * the timeout owns the call or after it finished (the call is gone: say so). Never a half state.
     */
    fun keepResult(context: Context, displayName: String): KeepResult {
        if (keep(context, displayName, fromUnansweredCheck = false)) return KeepResult.KEPT
        val held = AfterCallDecisions.peek(context, displayName)
        val timedOut = (held != null && held.timeoutClaimedAt != 0L && held.isBusy()) || AfterCallDecisions.wasDeletedByTimeout(context, displayName)
        return if (timedOut) KeepResult.ALREADY_DELETED_BY_TIMEOUT else KeepResult.NOTHING_WAITING
    }

    internal fun keep(context: Context, displayName: String, fromUnansweredCheck: Boolean): Boolean {
        val held = AfterCallDecisions.release(context, displayName)
        // The timeout owns the call, or files are being deleted: leave its worker alone (cancelling it would stop the delete half way).
        if (held == null && AfterCallDecisions.peek(context, displayName)?.isBusy() == true) return false
        AfterCallWork.cancelDelete(context, displayName)
        // Never from inside the check itself: cancelling the running worker would stop it mid-hand-off.
        if (!fromUnansweredCheck) AfterCallWork.cancelUnansweredCheck(context, displayName)
        if (held == null) return false
        AfterCallNotifier.cancel(context, held.notificationId)
        // In a worker, not here: the details-file copy searches the recordings folder through SAF, which on a
        // large folder can outlast a broadcast's time budget. Inline only when already in a worker, or when
        // the work cannot be enqueued — never dropped.
        if (fromUnansweredCheck || !AfterCallWork.scheduleKeep(context, held)) runHeldHandOffs(context, held)
        AppLogger.i(TAG, "Kept a held recording${if (fromUnansweredCheck) " (no answer in time)" else ""}")
        return true
    }

    /**
     * Keeps every held recording. For when "When a call ends" goes back to Keep: questions the user is no
     * longer being asked must not leave their recordings without a Drive copy or a transcript. Not one whose
     * Delete was tapped: that was an answer, and its delete is left to finish.
     */
    fun keepAll(context: Context): Int =
        AfterCallDecisions.all(context).filterNot { it.deleteRequested }.count { keep(context, it.displayName) }

    /**
     * Delete: show "Recording deleted · Undo" and delete for real after the Undo window. The entry stays held
     * meanwhile, so no sweep copies or transcribes a recording that is on its way out; it is marked, so the
     * 24-hour check deletes rather than keeps it if the delete work is ever lost. If the delete cannot be
     * scheduled at all it happens now, with no Undo — never left held.
     */
    fun delete(context: Context, displayName: String, notify: Boolean = true) {
        val held = AfterCallDecisions.setDeleteRequested(context, displayName, requested = true) ?: return
        // U8: the same words before and after the act, so the user sees one notice ("Moved to trash · Undo" when it goes there).
        val toTrash = TrashDeleteRouter.afterCallChoice(context) == com.baba.callvault.data.trash.DeleteChoice.TRASH
        if (notify) AfterCallNotifier.postDeleted(context, held, movedToTrash = toTrash) else AfterCallNotifier.cancel(context, held.notificationId)
        if (!AfterCallWork.scheduleDelete(context, displayName, AfterCallPolicy.DELETE_UNDO_WINDOW_MS, replace = true)) {
            AppLogger.w(TAG, "Could not schedule the delete; deleting now")
            runBlocking { deleteNow(context, displayName, fromUnansweredCheck = false) }
            return
        }
        AppLogger.i(TAG, "Delete requested; the recording goes after the Undo window")
    }

    /** Undo: cancel the pending delete and ask again. Returns whether the delete was undone. */
    fun undo(context: Context, displayName: String, repost: Boolean = true): Boolean {
        // Null: the delete already ran (it cleared the notification on its way) or is running now. Only a successful
        // undo cancels the work: a too-late Undo must leave the running delete to finish and clear its own entry (R3-1).
        // The worker checks "Delete tapped" inside its lock, so clearing it first is what stops a delete that starts meanwhile.
        val held = AfterCallDecisions.setDeleteRequested(context, displayName, requested = false) ?: return false
        AfterCallWork.cancelDelete(context, displayName)
        // Not repostIfStillWaiting: Undo is the user's own act just now, and must ask again even for a question
        // that was swiped away before Delete.
        if (repost) AfterCallNotifier.postQuestion(context, held)
        AppLogger.i(TAG, "Delete undone${if (repost) "; asking again" else ""}")
        return true
    }

    /** [undo] for a tap: an Undo that came too late (the files are being deleted right now) says so on screen. */
    fun undoAndTell(context: Context, displayName: String) {
        if (undo(context, displayName)) return
        if (AfterCallDecisions.peek(context, displayName)?.deleting != true) return
        AppLogger.i(TAG, "Undo refused: the recording is being deleted")
        toast(context, com.baba.callvault.R.string.after_call_undo_too_late)
    }

    /**
     * U8's Undo after the act: restores exactly [keys], the entries this call's Delete put in the trash (never another trash of the
     * same name). One that cannot come back stays in the trash, and the user is told. [keys] empty (unreadable on the notification):
     * nothing is restored, and the user is told.
     */
    suspend fun undoTrashAndTell(context: Context, displayName: String, keys: List<com.baba.callvault.data.trash.TrashKey>, notificationId: Int?) {
        val restored = com.baba.callvault.data.trash.TrashUndo.restore(context, keys.filter { it.displayName == displayName })
        notificationId?.let { AfterCallNotifier.cancel(context, it) }
        if (keys.isEmpty() || restored < keys.size) toast(context, com.baba.callvault.R.string.trashb_undo_failed)
    }

    /** The question was swiped away: still held, the 24-hour check still decides, but startup will not re-ask. */
    fun dismissed(context: Context, displayName: String) {
        AfterCallDecisions.setDismissed(context, displayName)
    }

    /**
     * Deletes a held recording everywhere — file, sidecars in both folders, catalog row and everything that
     * cascades from it — and then ends the wait. Called from the delete worker and the 24-hour check.
     *
     * The wait ends only AFTER the delete: if the process dies in between, or the provider refuses, the entry is
     * still held, so nothing sweeps, adopts or uploads the half-deleted file and the work retries (C137). A
     * delete that reports nothing removed counts as done only when the file is really gone (already deleted by
     * hand, say); a file that is still there keeps the entry held and returns false.
     */
    internal suspend fun deleteNow(context: Context, displayName: String, fromUnansweredCheck: Boolean): Boolean {
        val held = AfterCallDecisions.peek(context, displayName)
        if (held == null) {
            if (!fromUnansweredCheck) AfterCallWork.cancelUnansweredCheck(context, displayName)
            return false
        }
        // #539 (review H3): a call the trash holds is the trash's alone. Neither a Delete nor the timeout acts on it (a second trash
        // entry over the same documents, or with the trash Off a permanent delete of what sits in the trash); its wait just ends. The
        // trash unreadable: nothing is done and the call stays held, so a later run decides (BabApps #557).
        val trash = trashSnapshot(context) ?: run {
            AppLogger.w(TAG, "The trash could not be read; the held recording waits")
            return false
        }
        if (trash.holdsName(displayName) || trash.holdsDocument(held.uri)) {
            AfterCallDecisions.release(context, displayName)
            if (!fromUnansweredCheck) AfterCallWork.cancelUnansweredCheck(context, displayName)
            AfterCallNotifier.cancel(context, held.notificationId)
            CallEndLog.record(context, SafeLine.of(com.baba.callvault.utils.safelog.templates.TrashRouteLines.HELD_WITHDRAWN, Arg.count(1)))
            return false
        }
        // A delete nobody tapped (the timeout) must not take a Drive copy by name (R3-H1): see [timeoutDelete].
        val isTimeout = fromUnansweredCheck && !held.deleteRequested
        // The timeout claims the call first, in one compare-and-set: a Keep tapped from here on loses cleanly, one tapped before wins (M1).
        val claim = if (isTimeout) AfterCallDecisions.claimTimeout(context, displayName) else null
        if (isTimeout && claim == null) {
            AppLogger.i(TAG, "A held recording was answered before its timeout delete could start; nothing deleted")
            return false
        }
        // Each delete re-checks, inside the deleter's lock, that the answer it acts on still stands (round 3: N1, gap a).
        val run = DeleteRun(claim?.timeoutClaimedAt ?: 0L)
        var finished = false
        try {
            val result = if (isTimeout) TrashDeleteRouter.Explicit(timeoutDelete(context, held, run)) else explicitDelete(context, held, run)
            val deleted = result.gone
            run.lost?.let { lost ->
                // Always on: a delete that stood down because the answer changed while it waited for the lock.
                CallEndLog.record(context, SafeLine.of(CallLines.AFTERCALL_DELETE_STOOD_DOWN, Arg.recording(displayName), Arg.code(lost)))
                return false
            }
            if (!deleted && fileStillExists(context, held.uri)) {
                AppLogger.w(TAG, "A held recording could not be deleted and is still there; it stays held and the delete will be retried")
                return false
            }
            finished = true
            if (isTimeout) AfterCallDecisions.markTimeoutDeleted(context, displayName)
            AfterCallDecisions.releaseClaimed(context, displayName)
            if (!fromUnansweredCheck) AfterCallWork.cancelUnansweredCheck(context, displayName)
            // U8: a Delete that went to the trash keeps its "Moved to trash · Undo", now restoring exactly the entries it created.
            if (result.trashed.isNotEmpty()) AfterCallNotifier.postMovedToTrash(context, held, result.trashed)
            else AfterCallNotifier.cancel(context, held.notificationId)
            AppLogger.i(TAG, "Deleted a held recording: removed=$deleted${if (fromUnansweredCheck) " (no answer in time)" else ""}")
            return deleted
        } finally {
            // Anything that stopped the delete short (a refusal, a throw, a cancelled worker) gives the call back: an answer works again.
            // Not after a lost check: the call is then answered, or another check owns it, and there is nothing of ours to give back.
            if (!finished && run.lost == null) {
                if (isTimeout) AfterCallDecisions.unclaimTimeout(context, displayName, run.stamp) else AfterCallDecisions.endExplicitDelete(context, displayName)
            }
        }
    }

    /** One delete run's claim, as its in-lock checks leave it. Written on the deleter's IO thread, read after it returns. */
    private class DeleteRun(@Volatile var stamp: Long) {
        @Volatile var lost: AfterCallDecisions.ClaimLost? = null
    }

    /** The timeout's in-lock check (see [AfterCallDecisions.confirmTimeoutClaim]). */
    private fun confirmTimeout(context: Context, name: String, run: DeleteRun): Boolean {
        val check = AfterCallDecisions.confirmTimeoutClaim(context, name, run.stamp)
        if (check.lost != null) { run.lost = check.lost; return false }
        run.stamp = check.stamp
        return true
    }

    /** The user's own Delete: every copy by name, in both folders, as a library delete does. */
    private suspend fun explicitDelete(context: Context, held: AfterCallDecisions.Held, run: DeleteRun): TrashDeleteRouter.Explicit {
        val item = RecordingsRepository.RecordingItem(
            uri = held.uri,
            displayName = held.displayName,
            sizeBytes = 0L,
            lastModified = 0L,
            direction = null,
            displayDate = null,
            startedAtMillis = null,
            number = null,
        )
        // Inside the lock: an Undo that landed while this worker waited wins, and nothing is deleted.
        val stillWanted = {
            AfterCallDecisions.startExplicitDelete(context, held.displayName).also { if (!it) run.lost = AfterCallDecisions.ClaimLost.ANSWERED }
        }
        return runCatchingSuspend { recordingDeleter(context, item, stillWanted) }
            .onFailure { AppLogger.e(TAG, "Deleting a held recording failed", it) }
            .getOrDefault(TrashDeleteRouter.Explicit(false))
    }

    /**
     * The delete nobody asked for. NEVER by name: the phone copy goes by its own URI, and the Drive documents only when
     * [AfterCallTimeoutDrive] proves they are exactly what this phone uploaded during the wait, by those URIs. A Drive delete that
     * fails or is unknown writes no pending record (nobody asked for it; it is never retried later) and the copy stays visible.
     */
    private suspend fun timeoutDelete(context: Context, held: AfterCallDecisions.Held, run: DeleteRun): Boolean {
        val verdict = runCatchingSuspend { timeoutVerdict(context, held) }
            .getOrElse { AfterCallTimeoutDrive.Verdict.Keep(AfterCallTimeoutDrive.KeepReason.UNREADABLE) }
        // #539 U9: with the trash on, the same copies go to the trash instead (the owner's pick); with it off, today's deletes below.
        if (TrashDeleteRouter.timeoutGoesToTrash(context)) return timeoutTrash(context, held, verdict, run)
        // The call is claimed (see deleteNow), and each delete re-checks the claim inside the deleter's lock (round 3, N1): a claim
        // that ran out while this worker waited, was answered, or was taken over deletes nothing.
        val stillMine = { confirmTimeout(context, held.displayName, run) }
        val phone = runCatchingSuspend { copyDeleter(context, listOf(held.uri), true, stillMine) }
            .onFailure { AppLogger.e(TAG, "Deleting a held recording's phone copy failed", it) }
            .getOrNull()
        if (run.lost != null) return false
        var deleted = phone?.deleted == true
        // The Drive copy is touched only once the phone copy is gone (a refusal there means nothing else is removed), and only by URI.
        if (verdict is AfterCallTimeoutDrive.Verdict.Delete && phone?.isComplete == true) {
            val drive = runCatchingSuspend { copyDeleter(context, verdict.uris, false, stillMine) }
                .onFailure { AppLogger.e(TAG, "Deleting a held recording's own Drive copy failed", it) }
                .getOrNull()
            if (run.lost != null) return deleted
            deleted = deleted || drive?.deleted == true
            CallEndLog.record(context, SafeLine.of(CallLines.AFTERCALL_TIMEOUT_DRIVE_DELETED, Arg.recording(held.displayName), Arg.count(verdict.uris.size)))
        }
        return deleted
    }

    /**
     * #539 U9 with the trash on: exactly the copies [timeoutDelete] may take (the phone copy by its URI, and the Drive documents the
     * identity rule proved ours), never by name. When a Drive copy stays in the library (not proven ours, or the catalog cannot say),
     * the entry does not hide the call ([com.baba.callvault.data.transcripts.db.TrashEntry.hidesName] false): the live copy stays seen.
     */
    private suspend fun timeoutTrash(context: Context, held: AfterCallDecisions.Held, verdict: AfterCallTimeoutDrive.Verdict, run: DeleteRun): Boolean {
        val driveUris = (verdict as? AfterCallTimeoutDrive.Verdict.Delete)?.uris.orEmpty()
        // Hidden only when no catalogued Drive copy stays outside what this trash takes (review M2): a different Drive document
        // keeps the call visible. Read right before the trash; A's trash takes the lock itself, so it cannot be read inside it.
        val hidesName = !driveCopyRemains(context, held.displayName, listOf(held.uri) + driveUris)
        val stillMine = { confirmTimeout(context, held.displayName, run) }
        val routed = runCatchingSuspend { timeoutTrasher(context, held.displayName, listOf(held.uri) + driveUris, hidesName, stillMine) }
            .onFailure { AppLogger.e(TAG, "Moving a held recording to the trash failed", it) }
            .getOrNull()
        if (run.lost != null) return false
        val outcome = (routed as? TrashDeleteRouter.Routed.Trashed)?.outcome ?: return false
        return held.displayName in outcome.trashed
    }

    /**
     * Whether the catalog holds a Drive copy of [name] that is not among [taken] (the documents this trash takes); a catalog that
     * cannot be read says yes (show, never hide).
     */
    private suspend fun driveCopyRemains(context: Context, name: String, taken: List<Uri>): Boolean = runCatchingSuspend {
        val drive = com.baba.callvault.data.recordings.db.RecordingDatabase.get(context).recordingDao().findByName(name)?.driveUri
        val takenKeys = taken.map { RecordingDeleter.keyOf(it) }.toSet()
        drive != null && RecordingDeleter.keyOf(Uri.parse(drive)) !in takenKeys
    }.getOrDefault(true)

    /**
     * The timeout's trash. Automatic like the delete it replaces, so a distribution freeze holds it too (the outcome then reads as
     * failed and the call stays held). A seam for tests; [TrashDeleteRouter.afterCallTimeout] in the app.
     */
    @androidx.annotation.VisibleForTesting
    internal var timeoutTrasher: suspend (Context, String, List<Uri>, Boolean, () -> Boolean) -> TrashDeleteRouter.Routed =
        { context, name, uris, hidesName, stillWanted ->
            if (com.baba.callvault.data.settings.FreezeGate.holds(context, com.baba.callvault.data.settings.FrozenConsumer.AFTERCALL_TIMEOUT_DELETE)) {
                TrashDeleteRouter.Routed.Trashed(com.baba.callvault.data.trash.TrashOutcome.NOT_WANTED)
            } else {
                TrashDeleteRouter.afterCallTimeout(context, name, uris, hidesName, stillWanted)
            }
        }

    /** What the timeout may do with the Drive copy. A seam so a test can drive the provider. */
    @androidx.annotation.VisibleForTesting
    internal var timeoutVerdict: suspend (Context, AfterCallDecisions.Held) -> AfterCallTimeoutDrive.Verdict =
        { context, held -> AfterCallTimeoutDrive.verdict(context, held) }

    /**
     * Deletes single copies by URI (never by name). The last argument is asked inside the deleter's lock right before anything is
     * touched (false: nothing is deleted). A seam for tests; [RecordingDeleter.deleteCopies] in the app.
     */
    @androidx.annotation.VisibleForTesting
    internal var copyDeleter: suspend (Context, List<Uri>, Boolean, () -> Boolean) -> RecordingDeleter.DeleteOutcome =
        ::defaultCopyDeleter

    /** The timeout delete is automatic, so it does nothing while a distribution freeze holds; the outcome then reads as not complete. */
    private suspend fun defaultCopyDeleter(context: Context, uris: List<Uri>, recordPending: Boolean, stillWanted: () -> Boolean): RecordingDeleter.DeleteOutcome {
        if (com.baba.callvault.data.settings.FreezeGate.holds(context, com.baba.callvault.data.settings.FrozenConsumer.AFTERCALL_TIMEOUT_DELETE)) return RecordingDeleter.DeleteOutcome(false, emptyList(), failed = true)
        return RecordingDeleter.deleteCopies(context, uris, recordPending, stillWanted)
    }

    /**
     * The real delete, every copy by name. The last argument is asked inside the deleter's lock right before anything is touched
     * (false: nothing is deleted). A seam so tests can stand in for a provider that refuses or a process that dies.
     */
    @androidx.annotation.VisibleForTesting
    internal var recordingDeleter: suspend (Context, RecordingsRepository.RecordingItem, () -> Boolean) -> TrashDeleteRouter.Explicit =
        { context, item, stillWanted -> TrashDeleteRouter.afterCallExplicit(context, item, stillWanted) }

    /** The trash's names and documents, or null when it cannot be read. A seam for tests. */
    @androidx.annotation.VisibleForTesting
    internal var trashSnapshot: suspend (Context) -> com.baba.callvault.data.trash.TrashedKeys.Snapshot? =
        { com.baba.callvault.data.trash.TrashedKeys.snapshotOrNull(it) }

    /** Whether the file at [uri] is still there. A seam for tests; unreadable counts as gone (the old behaviour). */
    @androidx.annotation.VisibleForTesting
    internal var fileStillExists: (Context, Uri) -> Boolean = { context, uri ->
        runCatching { DocumentFile.fromSingleUri(context, uri)?.exists() == true }.getOrDefault(false)
    }

    /** Ends the wait and does nothing else: the recording is no longer in the catalog (a merge took it). */
    internal fun releaseOnly(context: Context, displayName: String) {
        val held = AfterCallDecisions.release(context, displayName) ?: return
        AfterCallWork.cancelDelete(context, displayName)
        AfterCallNotifier.cancel(context, held.notificationId)
        AppLogger.i(TAG, "A held recording left the catalog; its question was withdrawn")
    }

    /**
     * N2-083: the user deleted held recordings in the app. Called by [RecordingDeleter] after its lock is released, with
     * [done] = every name whose cascade COMPLETED in that run and the document keys of its copies that got
     * [com.baba.callvault.data.recordings.DeleteLog.Outcome.DELETED] (`doc.delete()` returned true). Never reads the
     * provider (H1): `DocumentFile.exists()` is false on any provider error, so it is no proof of "gone".
     *
     * A held name is withdrawn only when its held copy's document key is among the DELETED keys and its Delete was not
     * tapped on the question (that flow owns it). [survived] are names the user was told survive: their intent mark is
     * cleared (L7), so a later unrelated loss of the row is never read as a user delete.
     */
    fun withdrawDeleted(context: Context, done: Map<String, Set<String>>, survived: Set<String>) {
        survived.forEach { name ->
            val held = AfterCallDecisions.peek(context, name) ?: return@forEach
            if (held.userDeleteStarted) AfterCallDecisions.setUserDeleteStarted(context, name, started = false)
        }
        done.forEach { (name, deletedKeys) ->
            val held = AfterCallDecisions.peek(context, name) ?: return@forEach
            if (held.deleteRequested) return@forEach
            if (RecordingDeleter.keyOf(held.uri) !in deletedKeys) return@forEach
            withdraw(context, name)
        }
    }

    /**
     * #539: the user moved held recordings to the trash from the library. A trashed call has left the catalog, so its question is
     * withdrawn as for a delete, and its 24-hour check never acts on a call in the trash. Not one whose Delete was tapped on the
     * question: that flow owns it. Returns how many were withdrawn.
     */
    fun withdrawTrashed(context: Context, names: Collection<String>): Int = names.count { name ->
        val held = AfterCallDecisions.peek(context, name)
        held != null && !held.deleteRequested && withdraw(context, name, logLine = false)
    }

    /** Ends the wait for a recording the user deleted in the app: no hand-offs, no question, no delete work left. */
    private fun withdraw(context: Context, name: String, logLine: Boolean = true): Boolean {
        val held = AfterCallDecisions.release(context, name) ?: return false
        AfterCallWork.cancelDelete(context, name)
        AfterCallWork.cancelUnansweredCheck(context, name)
        AfterCallNotifier.cancel(context, held.notificationId)
        if (logLine) CallEndLog.record(context, SafeLine.of(CallLines.AFTERCALL_WITHDRAWN_DELETED))
        return true
    }

    /**
     * The start-up half of the withdraw (N2-083): only an entry with the user's own delete intent and no Delete tapped on the
     * question, and only when our own bookkeeping says the delete finished: the catalog row READ absent AND no pending
     * user-delete row. Either read failing is UNKNOWN: the question is kept. Returns whether it withdrew.
     */
    internal suspend fun withdrawIfDeletedByUser(context: Context, entry: AfterCallDecisions.Held): Boolean {
        if (!entry.userDeleteStarted || entry.deleteRequested) return false
        val inCatalog = catalogPresence(context, entry.displayName)
        val pending = RecordingDeleter.isPending(context, entry.displayName)
        if (inCatalog == null || pending == null) {
            CallEndLog.record(context, SafeLine.of(CallLines.AFTERCALL_WITHDRAW_UNKNOWN))
            return false
        }
        if (inCatalog || pending) return false
        withdraw(context, entry.displayName)
        return true
    }

    /** Whether the catalog has a row for the name; null when unread. A seam for tests. */
    @androidx.annotation.VisibleForTesting
    internal var catalogPresence: suspend (Context, String) -> Boolean? = { context, name -> RecordingCatalog.contains(context, name) }

    /**
     * Puts back what a killed process or a reboot can take away from a held recording: its 24-hour check
     * (KEEP, so a scheduled one is never pushed back; with what is left of the 24 hours, so an overdue one
     * runs now), its pending delete, and its question — unless the user swiped that away. Idempotent: run at
     * every app start, off the main thread.
     */
    fun reconcile(context: Context) {
        // Asking was switched off with recordings still waiting (or the switch's own keep-all was killed):
        // nobody will be asked about them, so keep them now. Those with Delete tapped are restored below.
        if (AppPreferences(context).getAfterCallMode() == AppPreferences.AfterCallMode.KEEP) {
            val kept = keepAll(context)
            if (kept > 0) AppLogger.i(TAG, "Asking is off; kept $kept waiting recording(s) at start")
        }
        val now = System.currentTimeMillis()
        // A held recording the user deleted in the app, whose delete finished by our own bookkeeping, loses its question
        // (N2-083). Its two reads are database reads, so those entries are settled on the process scope; every other entry is
        // restored here as before. A candidate that is not withdrawn is restored there, the same way.
        val (candidates, held) = AfterCallDecisions.all(context).partition { it.userDeleteStarted && !it.deleteRequested }
        held.forEach { restore(context, it, now) }
        if (held.isNotEmpty()) AppLogger.i(TAG, "Restored ${held.size} held recording(s) at start")
        if (candidates.isNotEmpty()) lastWithdrawCheck = com.baba.callvault.ProcessScope.scope.launch {
            candidates.forEach { entry ->
                val withdrawn = runCatchingSuspend { withdrawIfDeletedByUser(context, entry) }.getOrElse { e ->
                    CallEndLog.record(context, SafeLine.of(CallLines.AFTERCALL_WITHDRAW_UNKNOWN_CLASS, Arg.cls(e)))
                    false
                }
                if (!withdrawn) restore(context, entry, now)
            }
        }
    }

    /** The start-up withdraw check's job, so a test can wait for it. */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var lastWithdrawCheck: kotlinx.coroutines.Job? = null

    /** Puts back one held entry's 24-hour check, its pending delete and its question (see [reconcile]). */
    private fun restore(context: Context, entry: AfterCallDecisions.Held, now: Long) {
        runCatching {
            val name = entry.displayName
            val effective = effectiveChoice(context)
            if (effective.choice != AppPreferences.AfterCallUnanswered.WAIT) {
                AfterCallWork.scheduleUnansweredCheck(
                    context, name, AfterCallPolicy.remainingUnansweredDelayMs(entry.askedAt, now, effective.delayMs), replace = false,
                )
            }
            // 2.5.1 -> 2.5.2, or a route that was refused: a held call that never reached Drive is routed now (BabApps #548).
            if (!entry.driveRouted && !entry.deleteRequested && backsUpWhileHeld(context) && fileStillExists(context, entry.uri)) {
                routeAtCallEnd(context, entry.uri, name, entry.mimeType, isHeld = true)
            }
            if (entry.deleteRequested) {
                AfterCallWork.scheduleDelete(context, name, AfterCallPolicy.DELETE_UNDO_WINDOW_MS, replace = false)
            }
            if (AfterCallPolicy.shouldRepostQuestion(entry.deleteRequested, entry.dismissed)) {
                repostIfStillWaiting(context, entry)
            }
        }.onFailure { AppLogger.w(TAG, "Could not restore a held recording's question: ${it.message}") }
    }

    /**
     * The three hand-offs the finalize paths skip while a recording is held, in the order the VoIP path runs
     * them. Each on its own so one failing (Drive folder gone, say) does not cost the others.
     */
    internal fun runHeldHandOffs(context: Context, displayName: String, uri: Uri, mimeType: String, alreadyRouted: Boolean = false) {
        runCatching { TranscriptionScheduler.transcribeAfterCallIfEnabled(context, displayName) }
            .onFailure { AppLogger.w(TAG, "Could not queue transcription for a kept recording: ${it.message}") }
        // Backed up at call end and not Drive-only: nothing more to route (no second worker, no second proof). Drive-only routes again so
        // the proof runs and the phone copy leaves. A phone copy that is already gone (taken after the cap) has nothing to route; the
        // catalog row points at the Drive copy (R2-L1). An unreadable "exists" answer routes: the worker says "gone" itself if it is.
        val target = AppPreferences(context).getStorageTarget()
        val skipRoute = (alreadyRouted && target != com.baba.callvault.data.StorageTarget.DRIVE) || !phoneCopyMayExist(context, uri)
        if (!skipRoute) {
            runCatching { StorageRouter.route(context, uri, displayName, mimeType) }
                .onFailure { AppLogger.w(TAG, "Could not route a kept recording: ${it.message}") }
            runCatching {
                StorageRouter.routeSidecar(context, displayName, MetadataSidecar.sidecarNameFor(displayName), "application/json")
            }.onFailure { AppLogger.w(TAG, "Could not route a kept recording's details file: ${it.message}") }
        }
    }

    /** False only when the provider positively says the document is gone; an error is "may exist" (platform trap: exists() is false on errors). */
    private fun phoneCopyMayExist(context: Context, uri: Uri): Boolean =
        com.baba.callvault.system.storage.DocumentProbe.stateOf(context, uri) != com.baba.callvault.system.storage.DocState.MISSING

    private fun runHeldHandOffs(context: Context, held: AfterCallDecisions.Held) =
        runHeldHandOffs(context, held.displayName, held.uri, held.mimeType, held.driveRouted)
}
