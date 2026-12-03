/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.callswitch.CarrierUidSet
import com.baba.callvault.services.recording.callswitch.CompositeFrames
import com.baba.callvault.services.recording.callswitch.FarChoice
import com.baba.callvault.services.recording.callswitch.FarSinkHold
import com.baba.callvault.services.recording.callswitch.SinkPrivacyGuard
import com.baba.callvault.services.recording.callswitch.SwitchThresholds

/** One thing the composite hands its stream: a 20 ms stereo slot, or a change of the far source that applies from the next slot. */
internal sealed class CompositeOut {
    class Pcm(val stereo: ShortArray) : CompositeOut()

    /** [gapFrames] far frames of this change were zeros because the sink had nothing for them (design §4.2). */
    class Swap(val far: FarSrc, val gapFrames: Long) : CompositeOut()
}

/** Opens and closes the real loopback sink and its reader (`cv-sink-read`). The reader feeds [CallComposite.pushSink] and [CallComposite.onPlayerPoll]. */
internal interface SinkHost {
    fun open(composite: CallComposite): SwitchCode
    fun close()
}

/**
 * The recorder's composite source (design W5-G02-D3 r1.1 §4.2): VOICE_CALL is the clock and its NEAR channel is never touched; only the FAR channel
 * switches between VOICE_CALL's own far channel and the loopback sink. Frames are placed by BOOTTIME capture time, in 20 ms slots.
 *
 * Privacy (F3, the coordinator's 2026-12-03 decision): the sink's far samples sit in a [FarSinkHold] until a player read that began after them has
 * seen only carrier players. So the whole composite output runs [delayMs] behind capture time, near and far together, which keeps the two sides
 * aligned. A foreign player, an unreadable player list or a declared failure zeroes everything still held and deselects the sink at once; the far channel
 * then carries VOICE_CALL's own far side again from that moment, and the held window is kept as zeros. Another app's audio is never committed.
 *
 * Threading: [pushVc] and [drain] run on the stream's reader thread; [pushSink] and [onPlayerPoll] on the sink reader; [select] and [closeCandidate]
 * on a binder thread. Every shared field is behind [lock], held for microseconds and never across I/O.
 */
internal class CallComposite(
    private val rate: Int,
    private val nearCh: Int,
    private val nowMs: () -> Long,
    private val sinkHost: SinkHost? = null,
    private val delayMs: Long = SwitchThresholds.COMPOSITE_DELAY_MS,
    private val holdFactory: () -> FarSinkHold = { FarSinkHold() },
) : CompositePort {
    private class VcSlot(val atMs: Long, val stereo: ShortArray)
    private class Selection(val fromMs: Long, val far: FarSrc)

    private val lock = Any()
    private val slotMs = SwitchThresholds.ENVELOPE_HOP_MS.toLong()
    val slotFrames = (rate * slotMs / 1000).toInt()
    private val pending = ArrayDeque<VcSlot>()
    private val timeline = ArrayList<Selection>().apply { add(Selection(Long.MIN_VALUE, FarSrc.VC_FAR)) }
    private val committed = HashMap<Long, ShortArray>()
    private var hold: FarSinkHold? = null
    private var guard: SinkPrivacyGuard? = null
    private var lastEmittedFar = FarSrc.VC_FAR
    private var carrierCandidate = false

    /** Slots sent as zeros because the sink had nothing for them, and slots zeroed for privacy, for the always-on line. */
    var missingSinkSlots = 0
        private set
    val zeroedForPrivacy: Int get() = synchronized(lock) { hold?.zeroedCount ?: 0 }

    /** The last close reason of a sink the recorder deselected itself (a foreign player, an unreadable list): the app reads it through the reply's detail. */
    @Volatile var closedBy: SinkPrivacyGuard.CloseReason? = null
        private set

    override fun far(): FarSrc = synchronized(lock) { timeline.last().far }
    override fun near(): NearSrc = NearSrc.VC

    override fun openCandidate(uids: CarrierUidSet?, gen: Long): SwitchCode {
        if (uids == null) return SwitchCode.UNAVAILABLE // without the carrier set no player can be told from another app's
        val host = sinkHost ?: return SwitchCode.UNAVAILABLE
        synchronized(lock) {
            if (hold != null && guard?.reason == null) return SwitchCode.OK // already a live candidate
            val h = holdFactory()
            hold = h
            guard = SinkPrivacyGuard(uids, h) { why -> onSinkClosed(why) }
            carrierCandidate = true
            closedBy = null
        }
        val code = host.open(this)
        if (code != SwitchCode.OK) synchronized(lock) { hold = null; guard = null; carrierCandidate = false }
        return code
    }

    override fun closeCandidate() {
        val g: SinkPrivacyGuard?
        synchronized(lock) { g = guard }
        // A declared failure or the call's end: nothing held is verified any more, so it is zeroed (the guard does it) and the sink goes.
        g?.onCallEnded()
        runCatching { sinkHost?.close() }
    }

    override fun select(far: FarSrc, gen: Long): SwitchCode = synchronized(lock) {
        if (far == FarSrc.SINK && (hold == null || hold?.closed == true)) return SwitchCode.UNAVAILABLE
        if (timeline.last().far != far) timeline.add(Selection(nowMs(), far))
        SwitchCode.OK
    }

    // The K3 microphone is not part of this composite: it is refused, loudly, until its own wiring exists.
    override fun selectMic(gen: Long): SwitchCode = SwitchCode.REFUSED_NOT_CLEARED

    private fun onSinkClosed(why: SinkPrivacyGuard.CloseReason) {
        // Called from the guard, under no lock of ours when it comes from the poll; under [lock] never (the guard is invoked outside it). The deselect is immediate.
        synchronized(lock) {
            closedBy = why
            if (timeline.last().far != FarSrc.VC_FAR) timeline.add(Selection(nowMs(), FarSrc.VC_FAR))
        }
        runCatching { sinkHost?.close() }
    }

    /** The sink reader hands in a 20 ms mono slot at the VOICE_CALL rate, with its BOOTTIME capture time. */
    fun pushSink(atMs: Long, mono: ShortArray) {
        val h = synchronized(lock) { hold } ?: return
        h.hold(atMs, mono)
    }

    /** A player read that BEGAN at [readStartMs]; [uids] null when it failed. */
    fun onPlayerPoll(readStartMs: Long, uids: List<Int>?) {
        val g = synchronized(lock) { guard } ?: return
        g.onPoll(readStartMs, uids)
    }

    /** VOICE_CALL's chunk (whole 20 ms slots, stereo, interleaved) captured from [startMs]. */
    fun pushVc(startMs: Long, stereo: ShortArray) {
        val per = slotFrames * 2
        require(stereo.size % per == 0) { "whole slots" }
        synchronized(lock) {
            for (k in 0 until stereo.size / per) pending.addLast(VcSlot(startMs + k * slotMs, stereo.copyOfRange(k * per, (k + 1) * per)))
        }
    }

    /** What is due now: slots at least [delayMs] old, with every far slot the hold has verified. */
    fun drain(): List<CompositeOut> = emit(nowMs(), all = false)

    /** The end: the caller took one last bounded player read first. Everything leaves; unverified far slots are zeros. */
    fun finish(): List<CompositeOut> = emit(nowMs(), all = true)

    private fun emit(now: Long, all: Boolean): List<CompositeOut> {
        val out = ArrayList<CompositeOut>()
        synchronized(lock) {
            val h = hold
            if (h != null) {
                val leaving = if (all) h.finish() else h.releasable(now)
                for (s in leaving) committed[s.atMs / slotMs] = s.samples
            }
            // Ends when the queue is empty or the head is not yet due: each pass removes one slot.
            for (pass in 0..pending.size) {
                val head = pending.firstOrNull() ?: break
                if (!all && now - head.atMs < delayMs) break
                pending.removeFirst()
                val far = selectionAt(head.atMs)
                var gap = 0L
                if (far != lastEmittedFar) {
                    // The gap count of a change is how many far frames of THIS slot had no sink audio.
                    gap = if (far == FarSrc.SINK && !committed.containsKey(head.atMs / slotMs)) slotFrames.toLong() else 0L
                    out += CompositeOut.Swap(far, gap)
                    lastEmittedFar = far
                }
                val sink = if (far == FarSrc.SINK) committed[head.atMs / slotMs].also { if (it == null) missingSinkSlots++ } else null
                out += CompositeOut.Pcm(CompositeFrames.compose(head.stereo, nearCh, if (far == FarSrc.SINK) FarChoice.SINK else FarChoice.VC_FAR, sink, null))
                committed.remove(head.atMs / slotMs)
            }
            // A committed far slot older than anything pending can never be used: dropped, so the map stays small.
            val oldest = pending.firstOrNull()?.atMs
            if (oldest != null) committed.keys.removeAll { it < oldest / slotMs - 1 }
        }
        return out
    }

    private fun selectionAt(tMs: Long): FarSrc {
        var far = timeline[0].far
        for (s in timeline) if (s.fromMs <= tMs) far = s.far else break
        return far
    }
}
