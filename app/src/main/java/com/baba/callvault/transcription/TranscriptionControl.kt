/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import com.baba.callvault.utils.PromotedWork
import androidx.work.WorkManager
import com.baba.callvault.data.recordings.DriveTempCopy
import com.baba.callvault.utils.AppLogger

/**
 * The per-recording transcription cancel that G11's text delete and the recording cascade call (G10 §2.7, G11 R2-M1).
 *
 * It NEVER touches a recording outside [names]: no global abort, no "cancel every running id". For each name it:
 * 1. interrupts that recording's live runs, waiting or decoding, of the kinds the site table gives (r2 M3);
 * 2. cancels that recording's queued tap and after-call work by unique name, so a queued run cannot re-create text the
 *    user just deleted (enqueue/cancel only, no WorkManager query, so it is cheap and never waits);
 * 3. clears that recording's parked record.
 *
 * Each tap has its own unique work `cv_transcription_tap:<name>` (G10-B), so it is cancelled by name; the 2.5.1 shared chain
 * `cv_transcription_now` is never cancelled here because it would reach other recordings (its run of this recording still
 * meets the delete: its catalog row is gone, or G11-A2's stamp blocks its store). Renamed names are followed through
 * [RenameForwarding]. Their pass checkpoints are deleted too (G10-C §4.4, the cascade's directory per recording).
 */
object TranscriptionControl {

    private const val TAG = "CV:TranscriptionControl"

    /** The per-recording tap work name G10-B gives each tapped run. Cancelling a name with no work is a no-op. */
    const val TAP_WORK_PREFIX = "cv_transcription_tap:"

    enum class Scope { TRANSCRIPT, RECORDING }

    /** The kinds each scope reaches (G10 §2.0 site table). */
    fun kindsFor(scope: Scope): Set<RunKind> = when (scope) {
        // A summary written from deleted text would outlive it, so a text delete reaches the summary too; never a clip.
        Scope.TRANSCRIPT -> RunKind.TRANSCRIPTION + RunKind.SUMMARY
        Scope.RECORDING -> RunKind.ALL
    }

    /** Test seam: the WorkManager cancels, so a JVM test can see them without a WorkManager. */
    internal var cancelUniqueWork: (Context, String) -> Unit = { context, name ->
        PromotedWork.cancelUniqueWork(WorkManager.getInstance(context), name)
    }

    fun cancelFor(context: Context, names: Collection<String>, scope: Scope): Int {
        if (names.isEmpty()) return 0
        val resolved = resolvedNames(context, names)
        val reason = Interrupt.Delete(if (scope == Scope.RECORDING) Interrupt.Delete.Scope.RECORDING else Interrupt.Delete.Scope.TEXT)
        val reached = EngineRuns.interruptFor(resolved, kindsFor(scope), reason)
        resolved.forEach { name ->
            runCatching {
                cancelUniqueWork(context, TAP_WORK_PREFIX + name)
                cancelUniqueWork(context, TranscriptionScheduler.AFTER_CALL_WORK_PREFIX + name)
                // Both kinds' held records and parked work (a tap's and an after-call run's, G10-C K3).
                TranscriptionParking.keysFor(name).forEach { key ->
                    cancelUniqueWork(context, TranscriptionScheduler.PARKED_WORK_PREFIX + key)
                    TranscriptionParking.clear(context, key)
                }
            }.onFailure { AppLogger.w(TAG, "Could not cancel the queued work of a deleted recording: ${it.javaClass.simpleName}") }
        }
        // Their finished passes too (G10-C §4.4): the cascade's per-recording directory, for a text delete as for a recording.
        PassCheckpoint.deleteFor(context, resolved)
        // A tap's downloaded Drive copy goes with them (G10 §7.5, M13); a run still reading it was interrupted above.
        DriveTempCopy.deleteAllFor(context, resolved)
        if (reached > 0) AppLogger.i(TAG, "Interrupted $reached run(s) of ${resolved.size} deleted recording(s) ($scope)")
        return reached
    }

    /**
     * [names] plus every older name that forwards to one of them (G10 §3.2): work queued before a rename still carries the
     * old name in its unique name and tags, and it belongs to the same recording. Reads only the forwarding store.
     */
    internal fun resolvedNames(context: Context, names: Collection<String>): Set<String> =
        RenameForwarding.withNamesForwardingTo(context, names)
}
