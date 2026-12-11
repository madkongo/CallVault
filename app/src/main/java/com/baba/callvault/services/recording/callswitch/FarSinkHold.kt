/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

/** One slot (20 ms, in practice) of the far channel taken from the sink, with the time it was captured (BOOTTIME ms). */
class FarSlot(val atMs: Long, val samples: ShortArray, val zeroed: Boolean)

/**
 * The privacy hold of the sink's far samples (G02-D3, design r1.1 §2.3 with the coordinator's F3 decision: no foreign audio ever reaches the file).
 *
 * The recorder cannot see what a sink sample is: it can only see, once a second, which players are live. So the samples are HELD, and a slot is
 * committed to the encoder only when BOTH hold:
 *  1. it is at least [holdMs] old (longer than the poll period plus the bound of one read), and
 *  2. a player read that STARTED at or after the slot's end saw only carrier players (a clean read). A player that appeared after the slot ended
 *     cannot have put audio in it; a player that was there is seen by the read that starts after.
 * A foreign player, or a read that failed, zeroes EVERY held slot (kept as zeros, so the far channel's timeline stays whole) and closes the sink.
 * A held slot that outlives [maxHoldMs] (a stalled reader) is committed ZEROED, never raw. Honest zeros are better than another person's voice.
 *
 * Not thread-safe by design: the sink reader thread owns it (one writer, one drainer). The near side is not delayed: it is paired by capture time.
 */
class FarSinkHold(
    private val holdMs: Long = SwitchThresholds.FAR_HOLD_MS,
    private val maxHoldMs: Long = SwitchThresholds.FAR_HOLD_MAX_MS,
    private val slotMs: Long = SwitchThresholds.ENVELOPE_HOP_MS.toLong(),
) {
    private val held = ArrayDeque<FarSlot>()
    private var lastCleanReadStartMs = Long.MIN_VALUE

    /** True once a foreign player or a failed read closed the sink: nothing more is accepted from it. */
    var closed = false
        private set

    /** How many slots were zeroed instead of committed, for the always-on line (a count, never a name). */
    var zeroedCount = 0
        private set

    /** A sink slot enters the hold. False (and the samples are dropped) once the sink is closed. */
    fun hold(atMs: Long, samples: ShortArray): Boolean {
        if (closed) return false
        held.addLast(FarSlot(atMs, samples.copyOf(), zeroed = false))
        return true
    }

    /** A player read that STARTED at [readStartMs] saw only carrier players. */
    fun noteCleanRead(readStartMs: Long) {
        if (readStartMs > lastCleanReadStartMs) lastCleanReadStartMs = readStartMs
    }

    /** A player outside the carrier set, a failed read or the end of the managed call: every held sample becomes zeros and the sink closes. */
    fun noteForeignOrFailed() {
        closed = true
        val zeros = held.map { FarSlot(it.atMs, ShortArray(it.samples.size), zeroed = true) }
        zeroedCount += held.count { !it.zeroed }
        held.clear(); held.addAll(zeros)
    }

    /** The slots that may be committed at [nowMs], oldest first; they leave the hold. */
    fun releasable(nowMs: Long): List<FarSlot> {
        val out = ArrayList<FarSlot>()
        // Ends when the queue is empty or the head is not yet allowed out; each pass removes one slot, so it is bounded by the queue's size.
        for (pass in 0..held.size) {
            val head = held.firstOrNull() ?: break
            val age = nowMs - head.atMs
            val verified = head.zeroed || (age >= holdMs && lastCleanReadStartMs >= head.atMs + slotMs)
            when {
                verified -> out += held.removeFirst()
                age >= maxHoldMs -> { zeroedCount++; out += FarSlot(head.atMs, ShortArray(head.samples.size), zeroed = true); held.removeFirst() }
                else -> break
            }
        }
        return out
    }

    /**
     * The end of the call: everything still held leaves, in order. A slot a clean read has covered leaves as it is (the last second of the far side is not
     * thrown away); every other slot leaves ZEROED. The caller takes one last bounded player read first and feeds it to [noteCleanRead] or [noteForeignOrFailed].
     */
    fun finish(): List<FarSlot> {
        val out = held.map { s ->
            if (s.zeroed || lastCleanReadStartMs >= s.atMs + slotMs) s
            else { zeroedCount++; FarSlot(s.atMs, ShortArray(s.samples.size), zeroed = true) }
        }
        held.clear()
        return out
    }

    val heldCount: Int get() = held.size
}

/**
 * Turns each once-a-second player read into the hold's two answers, and closes the sink at most once (design §2.3 "Deselect at once").
 * [closeSink] deselects and closes the sink and writes the `Swapped(far=VC_FAR)` mark; it is called on the sink reader's thread.
 */
class SinkPrivacyGuard(
    private val carrier: CarrierUidSet,
    private val hold: FarSinkHold,
    private val closeSink: (CloseReason) -> Unit,
) {
    enum class CloseReason { FOREIGN_PLAYER, UID_READ_FAILED, CALL_ENDED, SINK_LOST }

    private var closedFor: CloseReason? = null

    /** [uids] is the live voice-communication players' uids, or null when the read failed or timed out. [readStartMs] is when the read BEGAN. */
    fun onPoll(readStartMs: Long, uids: List<Int>?) {
        if (closedFor != null) return
        when (carrier.classify(uids)) {
            CarrierUidSet.PlayerVerdict.CARRIER_ONLY -> hold.noteCleanRead(readStartMs)
            CarrierUidSet.PlayerVerdict.FOREIGN -> close(CloseReason.FOREIGN_PLAYER)
            CarrierUidSet.PlayerVerdict.UNREADABLE -> close(CloseReason.UID_READ_FAILED)
        }
    }

    /** The managed call is no longer up, or the app deselected (CANDIDATE_CLOSE). */
    fun onCallEnded() { if (closedFor == null) close(CloseReason.CALL_ENDED) }

    /** The sink's own read failed or ended (design §4.2 SINK_LOST): never an end of the capture; the far side falls back to VOICE_CALL's and nothing held is trusted. */
    fun onSinkLost() { if (closedFor == null) close(CloseReason.SINK_LOST) }

    val reason: CloseReason? get() = closedFor

    private fun close(why: CloseReason) {
        closedFor = why
        hold.noteForeignOrFailed()
        closeSink(why)
    }
}
