/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import android.content.Context
import android.content.SharedPreferences
import com.baba.callvault.utils.DurablePrefs

/**
 * The calls the gap sweep could not check, for Home's soft line and the report (G12-A2, design W3-G12 §3.2, M1): final not-judged
 * calls of the last [WINDOW_MS], the calls pending for [PENDING_AFTER_MS] or more, and the call-log steps found. In `cv_setup_health`;
 * written by the Home sweep's IO thread with `commit()`.
 */
@DurablePrefs(offMain = "the Home sweep on Dispatchers.IO")
class UncheckedCalls(private val prefs: SharedPreferences) {

    /** A call-log step kept for the report: the two calls and the size of the step. */
    data class LogStep(val olderCallAt: Long, val newerCallAt: Long, val stepMs: Long)

    /**
     * Records one sweep's result: its final not-judged calls join the list (older than the window or beyond [MAX_FINAL] drop), the
     * pending state is replaced, and the call-log steps found are kept (newest [MAX_STEPS]). Returns false when the commit failed.
     */
    fun record(nowMs: Long, result: SweepResult, steps: List<CallLogStep>): Boolean = synchronized(ExpectationHistory.LOCK) {
        val kept = readFinal(nowMs) + result.notJudged.map { it.startedAt }
        val editor = prefs.edit().putString(KEY_FINAL, kept.distinct().sortedDescending().take(MAX_FINAL).joinToString(","))
        if (result.pending.isEmpty()) editor.remove(KEY_PENDING_SINCE).remove(KEY_PENDING_COUNT)
        else {
            val since = prefs.getLong(KEY_PENDING_SINCE, 0L).takeIf { it > 0L } ?: nowMs
            editor.putLong(KEY_PENDING_SINCE, since).putInt(KEY_PENDING_COUNT, result.pending.size)
        }
        if (steps.isNotEmpty()) {
            val all = (readSteps() + steps.map { LogStep(it.olderCallAt, it.newerCallAt, it.step.stepMs) }).distinct().takeLast(MAX_STEPS)
            editor.putString(KEY_STEPS, all.joinToString(";") { "${it.olderCallAt},${it.newerCallAt},${it.stepMs}" })
        }
        editor.commit()
    }

    /** What Home's line counts: the not-judged calls of the last 30 days, and the pending ones once they have waited 7 days. */
    fun count(nowMs: Long): Int {
        val pendingSince = prefs.getLong(KEY_PENDING_SINCE, 0L)
        val pending = if (pendingSince > 0L && nowMs - pendingSince >= PENDING_AFTER_MS) prefs.getInt(KEY_PENDING_COUNT, 0) else 0
        return readFinal(nowMs).size + pending
    }

    /** The oldest of the counted calls (for "since <date>"), or null when nothing is counted. */
    fun oldestCounted(nowMs: Long): Long? = readFinal(nowMs).minOrNull()

    fun steps(): List<LogStep> = readSteps()

    private fun readFinal(nowMs: Long): List<Long> =
        prefs.getString(KEY_FINAL, null)?.split(',')?.mapNotNull { it.toLongOrNull() }.orEmpty().filter { it >= nowMs - WINDOW_MS }

    private fun readSteps(): List<LogStep> =
        prefs.getString(KEY_STEPS, null)?.split(';')?.mapNotNull { part ->
            val p = part.split(',')
            if (p.size != 3) null else LogStep(p[0].toLongOrNull() ?: return@mapNotNull null, p[1].toLongOrNull() ?: return@mapNotNull null, p[2].toLongOrNull() ?: return@mapNotNull null)
        }.orEmpty()

    companion object {
        const val WINDOW_MS = 30L * 24 * 60 * 60 * 1000
        const val PENDING_AFTER_MS = 7L * 24 * 60 * 60 * 1000
        private const val MAX_FINAL = 64
        private const val MAX_STEPS = 10
        private const val KEY_FINAL = "unchk_final"
        private const val KEY_PENDING_SINCE = "unchk_pending_since"
        private const val KEY_PENDING_COUNT = "unchk_pending_count"
        private const val KEY_STEPS = "unchk_log_steps"
        private const val FILE_NAME = "cv_setup_health"

        fun of(context: Context): UncheckedCalls =
            UncheckedCalls(context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE))
    }
}
