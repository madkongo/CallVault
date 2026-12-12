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

/** One thing the composite hands its stream: a 20 ms stereo slot, a change of the far source that applies from the next slot, or a span that was never captured. */
internal sealed class CompositeOut {
    class Pcm(val stereo: ShortArray) : CompositeOut()

    /** [gapFrames] far frames of this change were zeros because the sink had nothing for them (design §4.2). */
    class Swap(val far: FarSrc, val gapFrames: Long, val carryHeard: Boolean = false) : CompositeOut()

    /** [frames] frames (VOICE_CALL's rate) at this point of the timeline were never captured: the stream tells the encoder (a mark) and the gate re-arms. */
    class Gap(val frames: Long) : CompositeOut()
}

/** Opens and closes the real loopback sink and its reader (`cv-sink-read`). The reader feeds [CallComposite.pushSink] and [CallComposite.onPlayerPoll]. */
internal interface SinkHost {
    /** Opens the sink (bounded) and starts the reader. Never called under the composite's lock. */
    fun open(composite: CallComposite): SwitchCode

    /** Stops the reader and releases the sink; idempotent, never throws, never waits for the reader to finish (the reader may be the caller). */
    fun close()

    /** One last player read, taken by the stream's end before everything held leaves (bounded); the result goes to [CallComposite.onPlayerPoll]. A host with no sink does nothing. */
    fun finalPoll(composite: CallComposite) {}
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
 * Threading (round 3: every access to the hold is under [lock]; round 2 left [pushSink] and [onPlayerPoll] outside it, a race with [emit]):
 * [pushVc], [pushGap], [drain] and [finish] run on the stream's reader thread; [pushSink] and [onPlayerPoll] on the sink reader; [select] and
 * [closeCandidate] on a binder thread. Every shared field is behind [lock], held for microseconds and never across I/O. The sink host is closed
 * only AFTER the lock is released.
 */
internal class CallComposite(
    private val rate: Int,
    nearChannel: Int,
    private val nowMs: () -> Long,
    private val sinkHost: SinkHost? = null,
    private val delayMs: Long = SwitchThresholds.COMPOSITE_DELAY_MS,
    private val holdFactory: () -> FarSinkHold = { FarSinkHold() },
    private val initialFar: FarSrc = FarSrc.VC_FAR,
    /** The per-channel zero runs the app's trigger reads (design §2.1); null in a test that does not need them. */
    private val runs: CompositeRuns? = null,
    nearKnown: Boolean = true,
    /** The tester-report records (offset, sink closed, privacy); null in a test that does not read them. */
    private val trace: CompositeTrace? = null,
) : CompositePort {
    private sealed class Item(val atMs: Long)
    private class VcSlot(atMs: Long, val stereo: ShortArray) : Item(atMs)
    private class GapItem(atMs: Long, val frames: Long) : Item(atMs)
    private class Selection(val fromMs: Long, val far: FarSrc)

    private val lock = Any()
    private val slotMs = SwitchThresholds.ENVELOPE_HOP_MS.toLong()
    val slotFrames = (rate * slotMs / 1000).toInt()
    private val pending = ArrayDeque<Item>()
    private val timeline = ArrayList<Selection>().apply { add(Selection(Long.MIN_VALUE, initialFar)) }
    private val committed = HashMap<Long, ShortArray>()
    private var hold: FarSinkHold? = null
    private var guard: SinkPrivacyGuard? = null
    private var lastEmittedFar = initialFar
    private var hostCloseDue = false
    private val maxPending = ((delayMs + SwitchThresholds.COMPOSITE_QUEUE_SLACK_MS) / SwitchThresholds.ENVELOPE_HOP_MS).toInt()
    private var queueCapTold = false

    /** Set under [lock] when the stream has ended: no sink candidate may be opened after it (r5 Kotlin M3), or nobody would drain its hold or release its capture. */
    private var ended = false

    /** BOOTTIME ms of the last slot in which the sink, and VOICE_CALL's far channel, carried sound: the gate's `carryHeard` (design §4.4). */
    private val offsetClock = com.baba.callvault.services.recording.callswitch.OffsetLineClock()
    private var vcSlotsOut = 0
    private var sinkSlotsOut = 0
    private var lastVcSlotMs = Long.MIN_VALUE
    private var lastSinkSlotMs = Long.MIN_VALUE

    // The tester-report records that need a running state (design r4): VOICE_CALL's own channel levels, the far players' class, the output position for gap marks.
    private var carrierSet: CarrierUidSet? = null
    private var lastPlayerClass: CarrierUidSet.PlayerClass? = null
    private var levelPeak0 = 0
    private var levelPeak1 = 0
    private var levelSlots = 0
    private var levelStartMs = Long.MIN_VALUE
    private var levelsStartTold = false
    private var outSlots = 0L
    private var outGapFrames = 0L
    private var tsUntrustedTold = false

    /** VOICE_CALL's measured clock drift against BOOTTIME (parts per million), set by the stream's driver for the offset line. */
    @Volatile var driftPpm: Double = 0.0

    private var lastSinkSoundMs = Long.MIN_VALUE
    private var lastVcFarSoundMs = Long.MIN_VALUE

    /** Which VOICE_CALL channel is the user's (0 or 1): the app's learned channel map. Read at every slot, so a value sent with a switch call applies from then on. */
    @Volatile var nearCh: Int = nearChannel
        private set

    /**
     * False until the app has said which channel is the user's. A sink is never selected before then (it would be written over a guessed side), and no per-channel
     * run is published (it would be filed under the wrong name).
     */
    @Volatile var nearKnown: Boolean = nearKnown
        private set

    init { require(nearChannel == 0 || nearChannel == 1) { "nearCh" } }

    /** The app's learned channel map. Allowed only while the sink is not selected; a second, different value is ignored (the user's side does not change mid-call). */
    override fun setNearChannel(ch: Int) {
        if (ch != 0 && ch != 1) return
        synchronized(lock) {
            if (nearKnown) return
            nearCh = ch; nearKnown = true
        }
    }

    /** Slots sent as zeros because the sink had nothing for them, for the always-on line. */
    var missingSinkSlots = 0
        private set
    val zeroedForPrivacy: Int get() = synchronized(lock) { hold?.zeroedCount ?: 0 }

    /** The last close reason of a sink the recorder deselected itself (a foreign player, an unreadable list): the app reads it through the reply's detail. */
    @Volatile var closedBy: SinkPrivacyGuard.CloseReason? = null
        private set

    override fun far(): FarSrc = synchronized(lock) { timeline.last().far }
    override fun near(): NearSrc = NearSrc.VC

    /** A sink is open or held and not yet closed: the sink reader still has work. */
    val sinkLive: Boolean get() = synchronized(lock) { hold?.closed == false }

    override fun openCandidate(uids: CarrierUidSet?, gen: Long): SwitchCode {
        if (!nearKnown) return SwitchCode.REFUSED_BAD_ARGS // the user's channel is not told: a sink could land on the user's own side
        if (uids == null) return SwitchCode.UNAVAILABLE // without the carrier set no player can be told from another app's
        val host = sinkHost ?: return SwitchCode.UNAVAILABLE
        synchronized(lock) {
            if (ended) return SwitchCode.REFUSED_STOPPED
            if (hold != null && guard?.reason == null) return SwitchCode.OK // already a live candidate
            val h = holdFactory()
            hold = h
            guard = SinkPrivacyGuard(uids, h) { why -> onSinkClosed(why) }
            carrierSet = uids
            closedBy = null
            runs?.sinkOpened()
        }
        val code = host.open(this) // outside the lock: the open is bounded and may wait for the reader thread
        if (code != SwitchCode.OK) synchronized(lock) { hold = null; guard = null; runs?.sinkClosed() }
        // The stream may have ended while the sink opened: nobody drains that hold now, so the candidate is closed here, never left as an orphan.
        else if (synchronized(lock) { ended }) { closeCandidate(); return SwitchCode.REFUSED_STOPPED }
        return code
    }

    override fun closeCandidate() {
        // A declared failure or the call's end: nothing held is verified any more, so it is zeroed (the guard does it) and the sink goes.
        synchronized(lock) { guard?.onCallEnded() }
        closeHostIfDue()
        runCatching { sinkHost?.close() }
    }

    override fun select(far: FarSrc, gen: Long): SwitchCode = synchronized(lock) {
        if (far == FarSrc.SINK && !nearKnown) return SwitchCode.REFUSED_BAD_ARGS
        if (far == FarSrc.SINK && (hold == null || hold?.closed == true)) return SwitchCode.UNAVAILABLE
        if (timeline.last().far != far) timeline.add(Selection(nowMs(), far))
        SwitchCode.OK
    }

    // The K3 microphone is not part of this composite: it is refused, loudly, until its own wiring exists.
    override fun selectMic(gen: Long): SwitchCode = SwitchCode.REFUSED_NOT_CLEARED

    /** Called by the guard, always under [lock]. The deselect is immediate; the host is closed by the caller once the lock is free. */
    private fun onSinkClosed(why: SinkPrivacyGuard.CloseReason) {
        closedBy = why
        trace?.let { t ->
            val zeroed = hold?.zeroedCount ?: 0
            t.note(CompositeTrace.Event.SINK_CLOSED, why.name, zeroed.toLong(), (hold?.heldCount ?: 0).toLong())
            t.note(CompositeTrace.Event.SINK_PRIVACY, why.name, zeroed * slotMs)
        }
        runs?.sinkClosed()
        if (timeline.last().far != FarSrc.VC_FAR) timeline.add(Selection(nowMs(), FarSrc.VC_FAR))
        hostCloseDue = true
    }

    private fun closeHostIfDue() {
        val due = synchronized(lock) { hostCloseDue.also { hostCloseDue = false } }
        if (due) runCatching { sinkHost?.close() }
    }

    /** The sink reader hands in a 20 ms mono slot at the VOICE_CALL rate, with its BOOTTIME capture time. */
    fun pushSink(atMs: Long, mono: ShortArray) {
        synchronized(lock) {
            if (hold?.hold(atMs, mono) == true) {
                runs?.sink(mono)
                if (peak(mono, 0, 1) > SOUND_PEAK) lastSinkSoundMs = atMs
            }
        }
    }

    /** The end of the stream: one last bounded player read, so what the hold still has can leave verified (design §2.3). Never throws. */
    fun sinkHostFinalPoll() { runCatching { sinkHost?.finalPoll(this) } }

    /** The sink's own read failed or ended: a far-candidate event (design §4.2 `SINK_LOST`), never the end of the capture. */
    fun onSinkLost() {
        synchronized(lock) { guard?.onSinkLost() }
        closeHostIfDue()
    }

    /** A player read that BEGAN at [readStartMs]; [uids] null when it failed. */
    fun onPlayerPoll(readStartMs: Long, uids: List<Int>?) {
        synchronized(lock) {
            guard?.onPoll(readStartMs, uids)
            noteFarPlayerClass(uids)
        }
        closeHostIfDue()
    }

    /** VOICE_CALL's chunk (whole 20 ms slots, stereo, interleaved) captured from [startMs]. */
    fun pushVc(startMs: Long, stereo: ShortArray) {
        val per = slotFrames * 2
        require(stereo.size % per == 0) { "whole slots" }
        synchronized(lock) {
            for (k in 0 until stereo.size / per) {
                val slot = stereo.copyOfRange(k * per, (k + 1) * per)
                if (nearKnown) runs?.vc(slot, nearCh)
                if (peak(slot, 1 - nearCh, 2) > SOUND_PEAK) lastVcFarSoundMs = startMs + k * slotMs
                noteLevels(startMs + k * slotMs, slot)
                pending.addLast(VcSlot(startMs + k * slotMs, slot))
            }
        }
    }

    /** [frames] frames were not captured at [atMs] (a ring overrun): the span leaves in order with the slots around it, so the mark sits where the loss was. */
    fun pushGap(atMs: Long, frames: Long) {
        if (frames <= 0L) return
        synchronized(lock) { pending.addLast(GapItem(atMs, frames)) }
    }

    /** What is due now: slots at least [delayMs] old, with every far slot the hold has verified. */
    fun drain(): List<CompositeOut> = emit(nowMs(), all = false)

    /** The end: the caller took one last bounded player read first ([SinkHost.finalPoll]). Everything leaves; unverified far slots are zeros. */
    fun finish(): List<CompositeOut> {
        synchronized(lock) { ended = true }
        return emit(nowMs(), all = true)
    }

    private fun emit(now: Long, all: Boolean): List<CompositeOut> {
        val out = ArrayList<CompositeOut>()
        synchronized(lock) {
            val h = hold
            if (h != null) {
                val leaving = if (all) h.finish() else h.releasable(now)
                for (s in leaving) committed[Math.floorDiv(s.atMs + slotMs / 2, slotMs)] = s.samples
            }
            // Ends when the queue is empty or the head is not yet due: each pass removes one item.
            for (pass in 0..pending.size) {
                val head = pending.firstOrNull() ?: break
                // r5 M4: a queue longer than the delay plus a second can only be a wrong placement (a time in the future): the oldest slot leaves by arrival, so the capture is never stalled and the queue never grows without a bound.
                val overCap = pending.size > maxPending
                if (!all && !overCap && now - head.atMs < delayMs) break
                if (overCap && !queueCapTold) { queueCapTold = true; trace?.note(CompositeTrace.Event.TS_UNAVAILABLE, "NONE") }
                pending.removeFirst()
                if (head is GapItem) { noteGap(head.frames); out += CompositeOut.Gap(head.frames); continue }
                head as VcSlot
                val key = Math.floorDiv(head.atMs + slotMs / 2, slotMs)
                val far = selectionAt(head.atMs)
                var gap = 0L
                if (far != lastEmittedFar) {
                    // The gap count of a change is how many far frames of THIS slot had no sink audio.
                    gap = if (far == FarSrc.SINK && !committed.containsKey(key)) slotFrames.toLong() else 0L
                    val heardAt = if (far == FarSrc.SINK) lastSinkSoundMs else lastVcFarSoundMs
                    out += CompositeOut.Swap(far, gap, carryHeard = heardAt != Long.MIN_VALUE && head.atMs - heardAt <= SwitchThresholds.CARRY_HEARD_MS)
                    if (gap > 0L) noteGap(gap, counted = false)
                    // The far side's own clock shift is not applied by this composite (K2 shifts nothing yet): said as 0 and not measured, never as a measurement.
                    if (far == FarSrc.SINK) trace?.note(CompositeTrace.Event.K2_SHIFT, "NONE", 0L, 0L)
                    lastEmittedFar = far
                }
                val sink = if (far == FarSrc.SINK) committed[key].also { if (it == null) missingSinkSlots++ else { sinkSlotsOut++; lastSinkSlotMs = head.atMs } } else null
                vcSlotsOut++; lastVcSlotMs = head.atMs
                val composed = CompositeFrames.compose(head.stereo, nearCh, if (far == FarSrc.SINK) FarChoice.SINK else FarChoice.VC_FAR, sink, null)
                if (nearKnown) runs?.selected(composed, nearCh)
                out += CompositeOut.Pcm(composed)
                outSlots++
                committed.remove(key)
            }
            // The COMPOSITE_OFFSET line (design §4.2a): at the start and every 60 s, where the far side's slots sit against the near side's.
            if (trace != null && vcSlotsOut > 0 && offsetClock.due(now)) {
                val off = if (lastSinkSlotMs != Long.MIN_VALUE && lastVcSlotMs != Long.MIN_VALUE) kotlin.math.abs(lastVcSlotMs - lastSinkSlotMs) else 0L
                val farWord = if (lastEmittedFar == FarSrc.SINK) "SINK" else (if (nearCh == 0) "VC_CH1" else "VC_CH0")
                trace.note(CompositeTrace.Event.OFFSET, (if (nearCh == 0) "VC_CH0" else "VC_CH1") + ":" + farWord, off, kotlin.math.abs(driftPpm).toLong(), vcSlotsOut.toLong(), (if (lastEmittedFar == FarSrc.SINK) sinkSlotsOut else vcSlotsOut).toLong())
            }
            // A committed far slot older than anything pending can never be used: dropped, so the map stays small.
            val oldest = pending.firstOrNull()?.atMs
            if (oldest != null) { val oldestKey = Math.floorDiv(oldest + slotMs / 2, slotMs); committed.keys.removeAll { it < oldestKey - 1 } }
        }
        return out
    }

    /** Under [lock]. One GAP record: where on the output timeline (ms from its first frame) frames were not captured, and how long. [counted] false for a swap's own zeros, which sit inside a slot. */
    private fun noteGap(frames: Long, counted: Boolean = true) {
        val atMs = (outSlots * slotMs) + outGapFrames * 1000L / rate
        trace?.note(CompositeTrace.Event.GAP, "NONE", atMs, frames * 1000L / rate)
        if (counted) outGapFrames += frames
    }

    /** Under [lock]. VOICE_CALL's own channel peaks at the start (once, pinned) and every [LEVEL_EVERY_MS] (design r4: V-1 "each VOICE_CALL channel's level"). */
    private fun noteLevels(slotAtMs: Long, slot: ShortArray) {
        if (trace == null) return
        levelPeak0 = maxOf(levelPeak0, peak(slot, 0, 2)); levelPeak1 = maxOf(levelPeak1, peak(slot, 1, 2)); levelSlots++
        if (levelStartMs == Long.MIN_VALUE) levelStartMs = slotAtMs
        val windowMs = levelSlots * slotMs
        val due = if (!levelsStartTold) windowMs >= LEVEL_START_MS else windowMs >= LEVEL_EVERY_MS
        if (!due) return
        trace.note(CompositeTrace.Event.LEVELS, if (!levelsStartTold) "START" else "EVERY", levelPeak0.toLong(), levelPeak1.toLong(), windowMs, 0L, pinned = !levelsStartTold)
        levelsStartTold = true
        levelPeak0 = 0; levelPeak1 = 0; levelSlots = 0
    }

    /** Under [lock]. The class of the live far players, noted when it changes (V-1: is the carrier's own player in the set, or an app?). */
    private fun noteFarPlayerClass(uids: List<Int>?) {
        val set = carrierSet ?: return
        val cls = set.classOf(uids)
        if (cls == lastPlayerClass) return
        lastPlayerClass = cls
        trace?.note(CompositeTrace.Event.PLAYER_CLASS, cls.name, (uids?.size ?: 0).toLong())
    }

    /** The stream placed a chunk by its read moment because `getTimestamp` failed: told once, the pairing is untrusted from then on. Never throws. */
    fun noteTimestampUnavailable() {
        synchronized(lock) {
            if (tsUntrustedTold) return
            tsUntrustedTold = true
            trace?.note(CompositeTrace.Event.TS_UNAVAILABLE, "NONE")
        }
    }

    /** The largest absolute sample of [s] at [from], [from] + [step], ... */
    private fun peak(s: ShortArray, from: Int, step: Int): Int {
        var p = 0
        var i = from
        while (i < s.size) { val a = if (s[i] < 0) -s[i].toInt() else s[i].toInt(); if (a > p) p = a; i += step }
        return p
    }

    private fun selectionAt(tMs: Long): FarSrc {
        var far = timeline[0].far
        for (s in timeline) if (s.fromMs <= tMs) far = s.far else break
        return far
    }

    private companion object {
        /** A slot counts as sound above this peak (the verdict's own dither ceiling, as the gate's). */
        const val SOUND_PEAK = 100

        /** The first levels line after this much VOICE_CALL, then one every [LEVEL_EVERY_MS]. */
        const val LEVEL_START_MS = 1_000L
        const val LEVEL_EVERY_MS = 10_000L
    }
}
