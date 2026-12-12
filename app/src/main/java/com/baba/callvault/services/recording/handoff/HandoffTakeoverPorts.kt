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
    private val part1Route: RouteClass? = null,
    private val runAsync: ((Runnable) -> Unit)? = null,
    /** What the ask names as the source: null for the call's own VOICE_CALL key, or a K1 `COMPOSITE;near=..;uids=..` text (G02-D3). */
    askSourceText: String? = null,
) : TakeoverSegment.Ports {
    private val askSource: String = askSourceText ?: hooks.source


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
        runCatching { hooks.ask(pcmOut, ctlOut, askSource, targetRate, targetChannels, hooks.token) }.getOrNull()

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
                    BothSidesGate(ch, rate, reference.shape, nowMs, { channel, ms -> say(TakeoverLog.streamZero(channel, ms)) }, ::referenceAfterRoute, { say(TakeoverLog.muteUnreadable()) })
                },
                this.hooks.countState, hooks,
            )
        } catch (e: Throwable) {
            runCatching { own?.close() }
            throw e
        }
    }

    /** One look at the route and the reference stored for it. Immutable, so a reader never sees half of one. */
    private class RouteLook(val route: RouteClass?, val ref: ShapeReference)

    private fun lookNow(): RouteLook {
        val route = runCatching { hooks.routeNow() }.getOrNull()
        return RouteLook(route, runCatching { hooks.referenceForRoute(route) }.getOrDefault(ShapeReference.NONE))
    }

    /** The latest look (the AudioManager and the prefs are read off the relay thread, r4 Kotlin LOW); the first one is taken on the caller's thread. */
    @Volatile private var look: RouteLook = lookNow()
    private val refreshing = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The route class judged last. It starts as PART 1's route (the takeover may open after a switch), then moves at each judgement. Relay thread only. */
    @Volatile private var routeAtLastLook: RouteClass? = part1Route ?: look.route

    /**
     * Starts one refresh of [look] on its own short-lived thread, never two at once. The relay thread only starts it and never waits: a stalled
     * audio service can delay the answer, never the pipe reads. Refreshes also start at the first frame and at every gap and restore, which come
     * before the gate's judgements (a route change invalidates the capture, so it arrives as one of them).
     */
    private fun refreshRoute() {
        if (!refreshing.compareAndSet(false, true)) return
        val task = Runnable { try { look = lookNow() } finally { refreshing.set(false) } }
        try {
            (runAsync ?: { r -> Thread(r, "cv-takeover-route").apply { isDaemon = true }.start() })(task)
        } catch (e: Throwable) {
            refreshing.set(false)
        }
    }

    /**
     * Asked by the gate just before it would fail the SHAPE (first check and re-arms): did the route change since the last judgement, starting from
     * part 1's route (built-in, Bluetooth, wired)? If so, part 1's shape says nothing about this route, so the reference is the phone's stored shape
     * for the NEW route, else none (the whole-call rule alone), and the answer is logged. An unreadable route is not "unchanged": it is judged by the
     * lenient reference too. Null when the route is the same: the reference stands. Never blocks: it reads the cached look.
     */
    internal fun referenceAfterRoute(): CaptureShape? {
        refreshRoute()
        val seen = look
        if (seen.route != null && seen.route == routeAtLastLook) return null
        routeAtLastLook = seen.route
        say(TakeoverLog.shapeReference(seen.ref))
        return seen.ref.shape
    }

    override fun markGapNext(frames: Long) { encoder()?.markGapNext(frames) }
    override fun markGapAtStream(streamOutFrame: Long, frames: Long) { encoder()?.markGapAtStream(streamOutFrame, frames) }
    // The always-on log, as typed lines (r2 M3): the gate's result, the gap's clock, a stream gap, a restore, a zero side and the tail are what the
    // OP9 calibration and a field report need, so none of them is debug-only. A line is never allowed to throw into the relay thread.
    override fun streamGap(kind: TakeoverCtl.GapKind, ms: Long) { refreshRoute(); say(TakeoverLog.streamGap(kind, ms)) }
    override fun streamRestored() { refreshRoute(); say(TakeoverLog.streamRestored()) }
    override fun firstFrame(gap: FirstGap.Result) { firstFrameSeen = true; refreshRoute(); say(TakeoverLog.firstFrame(gap)) }
    override fun gateVerdict(verdict: GateVerdict, measured: CaptureShape, identicalPercent: Int, countedMs: Long) {
        say(TakeoverLog.gate(verdict, measured, identicalPercent, countedMs))
        runCatching { hooks.onGate(verdict, false) }
    }

    /** The far-only gate after a swap (G02-D3): the route decides what a Fail means (back to VOICE_CALL's far); it is never a segment end. */
    override fun farGateVerdict(verdict: GateVerdict, countedMs: Long) {
        runCatching { hooks.onGate(verdict, true) }
    }
    private fun say(line: com.baba.callvault.utils.safelog.SafeLine) { runCatching { hooks.line(line) } }

    override fun boottimeNowNs(): Long = boottimeNs()
    override fun audioEndBoottimeNs(): Long = audioEndNs()
    override fun targetRate(): Int = targetRate
    override fun registerCancel(cancel: (() -> Unit)?) = register(cancel)
    override fun compositeDelayMs(): Long =
        if (com.baba.callvault.server.CompositeSource.isComposite(askSource)) com.baba.callvault.services.recording.callswitch.SwitchThresholds.COMPOSITE_DELAY_MS else 0L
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
