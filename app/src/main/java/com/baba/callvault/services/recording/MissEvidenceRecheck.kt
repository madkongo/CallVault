/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The issue #29 gate for a missed app call, read again over a bounded window (BabApps #561). The gate asks whether anything on the
 * phone captures for a call; it ran the moment the start failed, before the calling app opened its own capture (about 10 s after
 * detection in the reporter's WhatsApp log), so every failed app call stayed silent. Now: told at once when the evidence is there;
 * otherwise read again at each of [delaysMs] (from the first read), stopping at the first capture seen or when the call ends. Exactly one
 * decision is made. An unreadable last reading is UNKNOWN and is told, never kept quiet; a mid-window one only waits for the next read.
 *
 * Each read is one binder call into AudioService (CallEvidence), at most [delaysMs].size + 1 per failed start, on [schedule]'s thread.
 */
internal class MissEvidenceRecheck(
    private val delaysMs: LongArray = DELAYS_MS,
    private val schedule: (Long, () -> Unit) -> Unit,
) {
    enum class Decision { TOLD_AT_ONCE, TOLD_LATER, TOLD_UNREADABLE, QUIET_CALL_ENDED, QUIET_NO_CAPTURE }

    /**
     * @param evidence true = a call capture is open; false = none; null = the list could not be read.
     * @param sameCall false once the call this miss belongs to has ended.
     * @param waiting said once when the first read is not a capture and the window starts.
     */
    fun run(evidence: () -> Boolean?, sameCall: () -> Boolean, waiting: () -> Unit, decided: (Decision) -> Unit) {
        if (evidence() == true) { decided(Decision.TOLD_AT_ONCE); return }
        if (delaysMs.isEmpty()) { decided(Decision.QUIET_NO_CAPTURE); return }
        waiting()
        step(0, evidence, sameCall, decided)
    }

    private fun step(i: Int, evidence: () -> Boolean?, sameCall: () -> Boolean, decided: (Decision) -> Unit) {
        val wait = delaysMs[i] - (if (i == 0) 0L else delaysMs[i - 1])
        schedule(wait) {
            if (!sameCall()) { decided(Decision.QUIET_CALL_ENDED); return@schedule }
            val seen = evidence()
            when {
                seen == true -> decided(Decision.TOLD_LATER)
                i == delaysMs.lastIndex -> decided(if (seen == null) Decision.TOLD_UNREADABLE else Decision.QUIET_NO_CAPTURE)
                else -> step(i + 1, evidence, sameCall, decided)
            }
        }
    }

    companion object {
        private const val TAG = "CV:VoipRec"

        /**
         * The coordinator's issue #29 gate for one missed app call: the evidence from [CallEvidence], every decision said always-on,
         * [tell] (the notice, whose own rules still apply) for a told decision. Re-reads run on the process scope's IO pool.
         */
        fun forMiss(context: Context, sameCall: () -> Boolean, tell: (Context) -> Unit) {
            val app = context.applicationContext ?: context
            MissEvidenceRecheck(schedule = ::later).run(
                evidence = { CallEvidence.activeCaptureSources(app)?.let { CallEvidence.corroboratesCall(it) } },
                sameCall = sameCall,
                waiting = { CallEndLog.record(app, SafeLine.of(VoipLines.CO_MISS_RECHECKING)) },
            ) { decision ->
                CallEndLog.record(app, SafeLine.of(lineFor(decision)))
                if (decision == Decision.TOLD_AT_ONCE || decision == Decision.TOLD_LATER || decision == Decision.TOLD_UNREADABLE) tell(app)
            }
        }

        internal fun lineFor(d: Decision): VoipLines = when (d) {
            Decision.TOLD_AT_ONCE -> VoipLines.CO_MISS_TOLD_AT_ONCE
            Decision.TOLD_LATER -> VoipLines.CO_MISS_TOLD_LATER
            Decision.TOLD_UNREADABLE -> VoipLines.CO_MISS_TOLD_UNREADABLE
            Decision.QUIET_CALL_ENDED -> VoipLines.CO_MISS_QUIET_ENDED
            Decision.QUIET_NO_CAPTURE -> VoipLines.CO_MISS_QUIET_NONE
        }

        /** One coroutine per pending re-read, owned by the process scope. A throw in a step is said and ends that miss's checks. */
        private fun later(delayMs: Long, block: () -> Unit) {
            com.baba.callvault.ProcessScope.scope.launch {
                delay(delayMs)
                try {
                    block()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: RuntimeException) {
                    AppLogger.w(TAG, "missed app call re-check threw: ${e.javaClass.simpleName}")
                }
            }
        }

        /** Every 3 s up to 24 s: past the ~10 s the reporter's WhatsApp took, inside the detector's 30 s ring allowance. */
        val DELAYS_MS = longArrayOf(3_000, 6_000, 9_000, 12_000, 15_000, 18_000, 21_000, 24_000)
    }
}
