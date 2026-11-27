/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.work.WorkManager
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
 * Seams to later batches, stated so nobody builds them here: the per-recording tap work name is G10-B's (until it lands,
 * taps share `cv_transcription_now`, which is never cancelled here because it would reach other recordings; such a run
 * still meets the delete: its catalog row is gone, or G11-A2's stamp blocks its store); forwarding of renamed names is
 * G10-B's (until then the resolved names are the names); checkpoints are G10-C's.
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
        WorkManager.getInstance(context).cancelUniqueWork(name)
    }

    fun cancelFor(context: Context, names: Collection<String>, scope: Scope): Int {
        if (names.isEmpty()) return 0
        val resolved = resolvedNames(names)
        val reason = Interrupt.Delete(if (scope == Scope.RECORDING) Interrupt.Delete.Scope.RECORDING else Interrupt.Delete.Scope.TEXT)
        val reached = EngineRuns.interruptFor(resolved, kindsFor(scope), reason)
        resolved.forEach { name ->
            runCatching {
                cancelUniqueWork(context, TAP_WORK_PREFIX + name)
                cancelUniqueWork(context, TranscriptionScheduler.AFTER_CALL_WORK_PREFIX + name)
                cancelUniqueWork(context, TranscriptionScheduler.PARKED_WORK_PREFIX + TranscriptionParking.Parked(name, null, false, null, false).key)
                TranscriptionParking.clear(context, TranscriptionParking.Parked(name, null, false, null, false).key)
            }.onFailure { AppLogger.w(TAG, "Could not cancel the queued work of a deleted recording: ${it.javaClass.simpleName}") }
        }
        if (reached > 0) AppLogger.i(TAG, "Interrupted $reached run(s) of ${resolved.size} deleted recording(s) ($scope)")
        return reached
    }

    /** Until G10-B's forwarding lands, a name resolves to itself (§2.7). */
    internal fun resolvedNames(names: Collection<String>): Set<String> = names.toSet()
}
