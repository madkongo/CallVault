/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording.handoff

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.baba.callvault.server.TakeoverCtl
import com.baba.callvault.server.TakeoverReply
import com.baba.callvault.utils.AppLogger

/**
 * The real ports of a [TakeoverSegment] (G02-D2): pipes, the recorder through [TakeoverHooks], the encoder's gap marks, and the recording's
 * pipe through its own duplicate of the write end (as a converted segment does), so the pipe's owner still closes the original exactly once.
 */
internal class HandoffTakeoverPorts(
    private val hooks: TakeoverHooks,
    private val recordingWriteFd: Int,
    private val targetChannels: Int,
    private val targetRate: Int,
    private val encoder: () -> HandoffEncoder?,
    private val reference: ShapeReference,
    private val audioEndNs: () -> Long,
    private val register: (cancel: (() -> Unit)?) -> Unit,
    private val tail: (Long) -> Unit,
    private val boottimeNs: () -> Long = SystemClock::elapsedRealtimeNanos,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
) : TakeoverSegment.Ports {

    override fun createPipes(): TakeoverSegment.Pipes? {
        var pcm: Array<ParcelFileDescriptor>? = null
        var ctl: Array<ParcelFileDescriptor>? = null
        return try {
            pcm = ParcelFileDescriptor.createPipe()
            ctl = ParcelFileDescriptor.createPipe()
            TakeoverSegment.Pipes(pcm[0], pcm[1], ctl[0], ctl[1])
        } catch (e: Exception) {
            AppLogger.w("CV:HandoffTakeover", "takeover pipes could not be made: ${e.javaClass.simpleName}")
            pcm?.forEach { runCatching { it.close() } }
            ctl?.forEach { runCatching { it.close() } }
            null
        }
    }

    override fun ask(pcmOut: ParcelFileDescriptor, ctlOut: ParcelFileDescriptor): String? =
        runCatching { hooks.ask(pcmOut, ctlOut, hooks.source, targetRate, targetChannels, hooks.token) }.getOrNull()

    override fun stopRecorder() { runCatching { hooks.stopRecorder() } }

    override fun newRelay(pcmIn: ParcelFileDescriptor, ctlIn: ParcelFileDescriptor, shape: TakeoverReply, hooks: TakeoverSegment.RelayHooks): TakeoverStreamRelay {
        var own: ParcelFileDescriptor? = null
        try {
            // The relay writes through its OWN duplicate; the adopted wrapper must never close the original, whatever dup() does.
            val tmp = ParcelFileDescriptor.adoptFd(recordingWriteFd)
            try { own = tmp.dup() } finally { tmp.detachFd() }
            val end = own
            val writer = RetryingFdWriter.over(end.fileDescriptor) { end.close() }
            return TakeoverStreamRelay(
                ParcelFileDescriptor.AutoCloseInputStream(pcmIn), ParcelFileDescriptor.AutoCloseInputStream(ctlIn), writer,
                targetChannels, targetRate,
                { ch, rate ->
                    BothSidesGate(ch, rate, reference.shape, nowMs, { channel, ms -> say(TakeoverLog.streamZero(channel, ms)) }, ::referenceAfterRoute)
                },
                this.hooks.countState, hooks,
            )
        } catch (e: Throwable) {
            runCatching { own?.close() }
            throw e
        }
    }

    /** The route class at the last look (the takeover's start, then each time the gate asked); only the relay thread asks after the first. */
    @Volatile private var routeAtLastLook: RouteClass? = runCatching { hooks.routeNow() }.getOrNull()

    /**
     * Asked by a re-armed gate just before it would fail the SHAPE (r3 HIGH): did the route change since the last look (built-in, Bluetooth, wired)?
     * If so, part 1's shape says nothing about this route, so the reference is re-derived from the phone's stored shape for the NEW route, else
     * none (the whole-call rule alone), and the answer is logged. An unreadable route is not "unchanged": it is judged by the lenient reference too.
     * Null when the route is the same: the reference stands.
     */
    internal fun referenceAfterRoute(): CaptureShape? {
        val now = runCatching { hooks.routeNow() }.getOrNull()
        if (now != null && now == routeAtLastLook) return null
        routeAtLastLook = now
        val ref = runCatching { hooks.referenceForRoute(now) }.getOrDefault(ShapeReference.NONE)
        say(TakeoverLog.shapeReference(ref))
        return ref.shape
    }

    override fun markGapNext(frames: Long) { encoder()?.markGapNext(frames) }
    override fun markGapAtStream(streamOutFrame: Long, frames: Long) { encoder()?.markGapAtStream(streamOutFrame, frames) }
    // The always-on log, as typed lines (r2 M3): the gate's result, the gap's clock, a stream gap, a restore, a zero side and the tail are what the
    // OP9 calibration and a field report need, so none of them is debug-only. A line is never allowed to throw into the relay thread.
    override fun streamGap(kind: TakeoverCtl.GapKind, ms: Long) { say(TakeoverLog.streamGap(kind, ms)) }
    override fun streamRestored() { say(TakeoverLog.streamRestored()) }
    override fun firstFrame(gap: FirstGap.Result) { firstFrameSeen = true; say(TakeoverLog.firstFrame(gap)) }
    override fun gateVerdict(verdict: GateVerdict, measured: CaptureShape, identicalPercent: Int, countedMs: Long) {
        say(TakeoverLog.gate(verdict, measured, identicalPercent, countedMs))
    }
    private fun say(line: com.baba.callvault.utils.safelog.SafeLine) { runCatching { hooks.line(line) } }

    override fun boottimeNowNs(): Long = boottimeNs()
    override fun audioEndBoottimeNs(): Long = audioEndNs()
    override fun targetRate(): Int = targetRate
    override fun registerCancel(cancel: (() -> Unit)?) = register(cancel)
    override fun addTail(ms: Long) { say(TakeoverLog.tail(ms)); tail(ms) }
    override fun resumed(gapMs: Long, shapeProven: Boolean) { claimed = true; runCatching { hooks.resumed(gapMs, shapeProven) } }

    @Volatile private var firstFrameSeen = false
    @Volatile private var claimed = false

    /** True when a capture was taken over (a first gap was made) but its both-sides check never passed: what follows the gap was never checked. */
    internal fun gapUnchecked(): Boolean = firstFrameSeen && !claimed

    /** Called once when the takeover is over, whatever it ended in: an unchecked gap is recorded for the end-of-call statement. Never throws. */
    internal fun noteEnd() { if (gapUnchecked()) encoder()?.noteTakeoverUnchecked() }
    override fun log(event: String) { AppLogger.i("CV:HandoffTakeover", event) }

    private companion object { const val TAG = "CV:HandoffTakeover" }
}
