/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.summary

import android.content.Context
import androidx.work.WorkManager
import com.baba.callvault.transcription.EngineRuns
import com.baba.callvault.transcription.Interrupt
import com.baba.callvault.transcription.RunKind
import com.baba.callvault.utils.AppLogger

/**
 * The per-recording summary cancel G11's summary-only delete calls (G10 §2.7). It never touches a recording outside
 * [names], and never a transcription or a clip: it interrupts only SUMMARY runs, as `Delete(TEXT)`, which ends the run as
 * "no summary (text deleted)", never "recording gone" (r2 M3).
 *
 * Seam: summaries share one APPEND_OR_REPLACE chain today, and cancelling a member of a chain cancels the members queued
 * after it (other recordings), so the chain is NOT cancelled here. G10-D gives each recording its own `cv_summary_run:<n>`
 * work, which this cancels by name; until then a queued summary of a deleted text meets C53's store check
 * (`upsertIfTranscriptUnchanged`) and stores nothing.
 */
object SummaryControl {

    private const val TAG = "CV:SummaryControl"

    /** G10-D's per-recording summary work name. Cancelling a name with no work is a no-op. */
    const val RUN_WORK_PREFIX = "cv_summary_run:"

    /** Test seam for the WorkManager cancel. */
    internal var cancelUniqueWork: (Context, String) -> Unit = { context, name ->
        WorkManager.getInstance(context).cancelUniqueWork(name)
    }

    fun cancelFor(context: Context, names: Collection<String>): Int {
        if (names.isEmpty()) return 0
        val reached = EngineRuns.interruptFor(names, setOf(RunKind.SUMMARY), Interrupt.Delete(Interrupt.Delete.Scope.TEXT))
        names.toSet().forEach { name ->
            runCatching { cancelUniqueWork(context, RUN_WORK_PREFIX + name) }
                .onFailure { AppLogger.w(TAG, "Could not cancel a deleted summary's queued work: ${it.javaClass.simpleName}") }
        }
        return reached
    }
}
