/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.summary

import android.content.Context
import com.baba.callvault.utils.PromotedWork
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
 * Each recording's summary is its own unique work `cv_summary_run:<n>` (G10-D, [SummaryScheduler.workNameFor]), which this
 * cancels by name; a 2.5.1 request on the old shared chain is never cancelled here (it would reach other recordings) and
 * meets the store's stamp check instead (G10 §2.7, §6.6).
 */
object SummaryControl {

    private const val TAG = "CV:SummaryControl"

    /** The per-recording summary work name's prefix (G10-D). Cancelling a name with no work is a no-op. */
    const val RUN_WORK_PREFIX = "cv_summary_run:"

    /** Test seam for the WorkManager cancel. */
    internal var cancelUniqueWork: (Context, String) -> Unit = { context, name ->
        PromotedWork.cancelUniqueWork(WorkManager.getInstance(context), name)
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
