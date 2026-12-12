/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.telephony.TelephonyManager
import com.baba.callvault.utils.safelog.templates.SessionLines

/**
 * Proof that a PHONE_STATE broadcast's number belongs to the call the live listener is following (#265, H3, L1;
 * G03 design note §3.2).
 *
 * In the post-boot window [CallMonitorService]'s listener is the call-state source and forwards no number, while the
 * broadcast that carries the number can arrive seconds late, after its own call ended or during the next one. So a
 * broadcast's number is attached only when all four checks hold:
 *  1. **same call:** both streams have counted the same number of call episodes (counters, never timestamps);
 *  2. **same phase:** the broadcast's state is the listener's current state;
 *  3. **no waiting call:** the listener has not seen RINGING during OFFHOOK in this episode;
 *  4. **age bound:** it arrives within [MAX_AGE_MS] of the listener entering that phase.
 *
 * Each stream counts its own episodes; an episode begins at the first non-IDLE state after an IDLE. A count only
 * means something from the stream's first IDLE on, so after [reset] (process start, window start, window end) nothing
 * is attached until BOTH streams have seen IDLE (L1). A lost broadcast makes the counts drift: the first check then
 * fails, the number stays unknown and the call is recorded, which is the safe direction.
 *
 * One process-level object ([process]); both streams call it on the main thread, and every method is synchronized.
 * Pure apart from that: time is passed in.
 */
class BroadcastEpisodes {

    /** What to do with one broadcast. */
    sealed class Verdict {
        data class Attach(val number: String) : Verdict()

        /** @param failedCheck the check that failed, for the always-on line; null when there was no number to attach. */
        data class Ignore(val failedCheck: FailedCheck?) : Verdict()
    }

    private class Stream {
        var synced = false
        var count = 0
        var state = TelephonyManager.CALL_STATE_IDLE

        /** Synced at a known IDLE (the listener's first callback reads IDLE): counting starts at 0 from here. */
        fun syncAtIdle() {
            synced = true
            count = 0
            state = TelephonyManager.CALL_STATE_IDLE
        }

        /** @return whether this event began a new episode. */
        fun onState(newState: Int): Boolean {
            if (newState == TelephonyManager.CALL_STATE_IDLE) {
                if (!synced) {
                    synced = true
                    count = 0
                }
                state = newState
                return false
            }
            val begins = state == TelephonyManager.CALL_STATE_IDLE
            if (begins && synced) count++
            state = newState
            return begins
        }
    }

    private var listener = Stream()
    private var broadcast = Stream()
    private var listenerPhaseSinceMs = 0L
    private var listenerSawWaitingCall = false
    private var listenerHadFirst = false

    @Synchronized
    fun reset() {
        listener = Stream()
        broadcast = Stream()
        listenerPhaseSinceMs = 0L
        listenerSawWaitingCall = false
        listenerHadFirst = false
    }

    /** A state from the live listener. */
    @Synchronized
    fun onListener(state: Int, nowMs: Long) {
        // r2 B1-1: the listener's FIRST callback after registration is the platform's current state, read without a
        // binder call. IDLE there is a known no-call moment for both streams, so both start counting from it, even when
        // no IDLE broadcast arrives at boot. Any other first state (registered mid-call) syncs nothing: each stream then
        // waits for a real IDLE, as before. Stale broadcasts from before it are stopped by the episode, phase and age
        // checks.
        if (!listenerHadFirst) {
            listenerHadFirst = true
            if (state == TelephonyManager.CALL_STATE_IDLE) {
                listener.syncAtIdle()
                broadcast.syncAtIdle()
                listenerSawWaitingCall = false
                listenerPhaseSinceMs = nowMs
                return
            }
        }
        val previous = listener.state
        val begins = listener.onState(state)
        if (begins || state == TelephonyManager.CALL_STATE_IDLE) listenerSawWaitingCall = false
        if (state == TelephonyManager.CALL_STATE_RINGING && previous == TelephonyManager.CALL_STATE_OFFHOOK) {
            listenerSawWaitingCall = true
        }
        if (state != previous) listenerPhaseSinceMs = nowMs
    }

    /** A broadcast (the receiver keeps counting while it ignores the state). */
    @Synchronized
    fun onBroadcast(state: Int, number: String?, nowMs: Long): Verdict {
        broadcast.onState(state)
        if (state == TelephonyManager.CALL_STATE_IDLE || number.isNullOrBlank()) return Verdict.Ignore(null)
        val failed = when {
            !listener.synced || !broadcast.synced -> FailedCheck.NOT_SYNCED
            broadcast.count != listener.count -> FailedCheck.EPISODE
            state != listener.state -> FailedCheck.PHASE
            listenerSawWaitingCall -> FailedCheck.WAITING_CALL
            nowMs - listenerPhaseSinceMs > MAX_AGE_MS -> FailedCheck.AGE
            else -> null
        }
        return if (failed == null) Verdict.Attach(number) else Verdict.Ignore(failed)
    }

    /** The check that kept a broadcast's number from being attached; each is a word of ours for the always-on line. */
    enum class FailedCheck(val line: SessionLines) {
        NOT_SYNCED(SessionLines.CHECK_NOT_SYNCED),
        EPISODE(SessionLines.CHECK_EPISODE),
        PHASE(SessionLines.CHECK_PHASE),
        WAITING_CALL(SessionLines.CHECK_WAITING_CALL),
        AGE(SessionLines.CHECK_AGE),
    }

    companion object {
        /** The age bound of check 4. Only a bound: the episode counters are the key. */
        const val MAX_AGE_MS = 10_000L

        /** The one process-level instance (L1). */
        val process = BroadcastEpisodes()
    }
}
