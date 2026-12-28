/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.calls.SimChoice
import com.baba.callvault.data.health.SetupHealthStore
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.RecordSimGate
import com.baba.callvault.services.recording.RecordSimPolicy
import com.baba.callvault.services.recording.RecordingForegroundService
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.RedirectedCall
import com.baba.callvault.utils.runCatchingSuspend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Which SIM this call is on, and whether automatic recording should start or offer Record.
 *
 * Kept off [CallSessionManager] so that file stays at its size ceiling. A per-SIM IDLE is not a
 * call end; only the device-wide phone state drives [clear].
 */
internal class CallSimSession(
    private val appContext: Context,
    private val preferences: AppPreferences,
) {
    private var simHint: Int? = null
    private var outgoingSim: Pair<Int, Long>? = null
    var slot: Int? = null
        private set
    private var excusedUnrecorded = false

    fun noteOutgoing(slot: Int?) {
        outgoingSim = slot?.let { it to SystemClock.elapsedRealtime() }
    }

    fun noteHint(slot: Int?) {
        if (slot != null) simHint = slot
    }

    /** The dialler named a SIM recently enough to belong to the call going off-hook now. */
    private fun freshOutgoingSlot(): Int? =
        outgoingSim?.takeIf { SystemClock.elapsedRealtime() - it.second <= RedirectedCall.MAX_DIAL_LEAD_MS }?.first

    /**
     * In-process sources first. When auto-record is one SIM and they cannot tell, wait briefly for the
     * per-SIM broadcast, then read the telephony registry (one call state per phone).
     */
    suspend fun resolve(): Int? {
        val outgoing = freshOutgoingSlot()
        val first = withContext(Dispatchers.IO) {
            ActiveCallSim.identify(appContext, simHint, outgoing, registryDump = null)
        }
        val resolved = if (first != null || preferences.getRecordAutoSim() !is SimChoice.Only) {
            first
        } else {
            delay(BROADCAST_WAIT_MS)
            val dump = withContext(Dispatchers.IO) {
                val text = runCatchingSuspend { RecorderConnection.service?.diagnosticDump("call_sim", null) }.getOrNull()
                val brief = text?.lineSequence()?.filter { it.isNotBlank() }?.take(12)?.joinToString(" | ")
                AppLogger.i(TAG, "registry: ${brief?.ifBlank { null } ?: "none"}")
                text
            }
            withContext(Dispatchers.IO) {
                ActiveCallSim.identify(appContext, simHint, freshOutgoingSlot(), dump)
            }
        }
        slot = resolved
        return resolved
    }

    /** What an automatic recording does once the carrier rules said RECORD. */
    fun plan(direction: RecordingDirection, recordFromAnswer: Boolean, startRefusals: Int): SimRecordPlan {
        val decision = RecordSimGate.onCallStarting(appContext, slot)
        val label = RecordSimGate.labelOf(appContext, slot)
        if (decision == RecordSimPolicy.Decision.OFFER) {
            excusedUnrecorded = true
            AppLogger.i(TAG, "Not auto-recording this $direction call; offering Record.")
            return SimRecordPlan(CarrierDecision.Code.OFFER, label, RecordingForegroundService.ACTION_STANDBY, includeLabel = true)
        }
        excusedUnrecorded = false
        val atAnswer = direction == RecordingDirection.OUTGOING && recordFromAnswer
        return if (atAnswer) {
            AppLogger.i(TAG, "Sending standby INTENT for $direction call; recording starts when it is answered.")
            SimRecordPlan(
                CarrierDecision.Code.RECORD_AT_ANSWER, label, RecordingForegroundService.ACTION_STANDBY,
                includeLabel = false, autoRecorded = true, waitForAnswer = true,
            )
        } else {
            AppLogger.i(TAG, "Sending start INTENT for $direction call to RecordingForegroundService.")
            SimRecordPlan(
                CarrierDecision.Code.RECORD, label, RecordingForegroundService.ACTION_START_RECORDING,
                includeLabel = true, autoRecorded = true, reportGap = startRefusals == 0,
            )
        }
    }

    fun onIdle() {
        if (excusedUnrecorded) {
            SetupHealthStore(appContext).observeCall(System.currentTimeMillis())
            excusedUnrecorded = false
        }
        simHint = null
        slot = null
        outgoingSim = null
    }

    private companion object {
        const val TAG = "CV:RecordSim"
        const val BROADCAST_WAIT_MS = 600L
    }
}

/** The command [CallSessionManager] sends when the carrier rules said to record. */
internal data class SimRecordPlan(
    val code: CarrierDecision.Code,
    val label: String?,
    val action: String,
    val includeLabel: Boolean,
    val autoRecorded: Boolean = false,
    val waitForAnswer: Boolean = false,
    val reportGap: Boolean = false,
)
