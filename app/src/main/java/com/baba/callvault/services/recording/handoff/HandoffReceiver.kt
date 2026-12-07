/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording.handoff

import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MicHealLines as M
import com.baba.callvault.utils.safelog.templates.MiscLines as L
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import com.baba.callvault.integrations.adb.BoundedName

/**
 * App-side receiver + controller for the audio-capture handoff ("Resilient recording", Option B).
 *
 * The recording engine calls [begin] with the output target BEFORE asking the daemon to start the
 * handoff. The daemon then pushes the `IAudioRecord` binder + cblk ashmem fd, which lands in [onReceived]
 * (routed by `RecorderBinderProvider`) on a binder thread. This object holds the binder — an independent
 * ref in the APP's binder_proc = keep-alive — and runs the full app-side capture: a native thread drains
 * the cblk ring to a pipe while [HandoffEncoder] reads the pipe and encodes into the engine's SAF output
 * fd. Killing the daemon mid-capture does NOT stop it: the track survives on the app's ref and the encode
 * is local. [stop] flips the stop flag and waits for the container to finalise.
 */
object HandoffReceiver {
    private const val T = "CV:HandoffRecv"

    private const val MAX_SECONDS = 4 * 60 * 60 // safety cap if a stop signal is ever lost
    private const val ENCODE_GRACE_MS = 1000L  // after the pipes are closed (was 2 s; the drain join below took 1 s of it)
    private const val ENCODE_JOIN_MS = 8000L    // bound the wait for the encoder to finalise the container

    /** How long a late stop waits for the native drain to return after asking it to abandon its final flush (N2-030). */
    private const val DRAIN_JOIN_MS = 1000L

    /** The longest [stop] can block its caller (the engine's release, on main): 10 s, as before BabApps #432. */
    internal const val STOP_MAIN_BOUND_MS = ENCODE_JOIN_MS + DRAIN_JOIN_MS + ENCODE_GRACE_MS

    /** The native stage cap (N2-031): this many seconds of audio waiting for a reader that stopped reading ends the drain. */
    private const val STAGE_CAP_SECONDS = 30

    /** Byte offset of the stop buffer's second int: "abandon the final flush" (read by audiohandoff.cpp). */
    private const val ABANDON_FLUSH_OFFSET = 4

    /** Byte offset of the stop buffer's third int: "end this segment only" (G02-D3 K1, read by audiohandoff.cpp). */
    private const val SEGMENT_END_OFFSET = 8

    /** Output target the engine hands over (via [begin]) before starting the handoff. */
    /** A session's file written straight into the user's folder (no staging file): what the stuck-mic heal catalogues after it stopped the session (#403). */
    data class DirectOutput(val uri: android.net.Uri, val displayName: String, val startedAtMillis: Long)

    data class Target(
        val outputFd: FileDescriptor,
        val mime: String,
        val muxerFormat: Int,
        val bitRate: Int,
        val downmixToMono: Boolean,
        /** The AAC sample journal (G02-E §2b), app-side: the handoff encoder writes it. None for Opus or no journal. */
        val journal: com.baba.callvault.media.journal.JournalSink = com.baba.callvault.media.journal.JournalSink.None,
        /** The call's capture session: the turns and levels this capture measures are published under it (N2-050). */
        val captureSessionId: Long = com.baba.callvault.server.CaptureSessionIds.NONE,
    )

    @Volatile private var pending: Target? = null
    // Strong ref so the app's binder_proc keeps the RecordHandle ref (keep-alive after the daemon dies).
    @Volatile private var held: IBinder? = null
    @Volatile private var cblk: ParcelFileDescriptor? = null
    @Volatile private var stopFlag: ByteBuffer? = null
    @Volatile private var encodeThread: Thread? = null

    /** The native drain's thread (cv-handoff-drain), kept so [stop] can wait for it before touching an fd native owns (N2-030). */
    @Volatile private var drainThread: Thread? = null

    /**
     * Asks the daemon for a fresh capture, mid-call. Supplied by the engine at [begin], because this
     * object is Context-less and sits on the push path.
     */
    @Volatile private var requestRearm: (() -> Boolean)? = null

    /** Where the always-on line about an early end goes (the transport timeline); Context-less like the rest of this object. */
    @Volatile private var onEvent: ((SafeLine) -> Unit)? = null

    /** Whether the phone call is still up (null when it cannot be told); supplied by the engine, Context-less like the rest. */
    @Volatile private var callUp: (() -> Boolean?)? = null

    @Volatile internal var callEndWaitMsForTest: Long = HandoffCallEnd.DEFAULT_WAIT_MS

    /**
     * The capture is over while no stop has been requested. Before it is reported as an early end, the call state is asked
     * and the call-ended event is given a bounded moment (review C33): a track that drops at hang-up and a recorder that
     * refuses the re-arm look exactly like an early end otherwise. Returns true when it was reported as an early end.
     */
    internal fun endForGoodUnlessCallOver(exit: AudioHandoffNative.DrainExit, outcome: HandoffEarlyEnd.Outcome, rearms: Int, session: Long = sessionId): Boolean {
        val verdict = HandoffCallEnd.settle(
            callUp = callUp,
            stopRequested = { isStoppingFor(session) || session != sessionId || (stopFlag?.getInt(0) ?: 0) != 0 },
            waitMs = callEndWaitMsForTest,
        )
        AppLogger.i(T, "capture ended (${exit.label}, ${outcome.label}): call-end check says $verdict")
        if (verdict == HandoffCallEnd.Verdict.CALL_ENDED) {
            runCatching { onEvent?.invoke(SafeLine.of(L.HO_END_OF_CALL, Arg.code(exit), Arg.code(verdict))) }
            return false
        }
        captureEndedForGood(exit, outcome, rearms, session)
        return true
    }

    /** Takes an always-on microphone snapshot with this label (BabApps #95); the engine supplies it. Runs off-thread. */
    @Volatile private var onSnapshot: ((SafeLine) -> Unit)? = null

    /**
     * Told once, at once, when the capture ends for good while the call may still be up (budget spent or rebuild failed),
     * with the always-on line. The engine uses it to stop saying "recording" (review C33). Context-less like the rest.
     */
    @Volatile private var onCaptureEnded: ((SafeLine) -> Unit)? = null

    /** Whether a target is waiting for a delivery; false once a capture has ended for good. For tests and the log. */
    internal val hasPendingTarget: Boolean get() = pending != null

    private fun snapshot(label: SafeLine) { runCatching { onSnapshot?.invoke(label) } }

    /** When the current capture began, for the completeness check in [stop]. */
    @Volatile private var captureStartedAtMs: Long = 0L

    /** The live encoder, so [stop] can read how much audio actually reached the file. */
    @Volatile private var encoderRef: HandoffEncoder? = null

    /** Set while the supervisor is waiting for a re-armed delivery, so [onReceived] routes it. */
    @Volatile private var awaitingRearm = false

    /**
     * The recording this receiver is serving, counted up by every [begin]. Everything a drain thread does that touches shared
     * state is checked against the session it started in, so a drain still inside its 4 s rebuild wait cannot take the next
     * call's delivery, report into it or reset its stop state (review C33 / C135, fix round 2).
     */
    @Volatile private var sessionId: Long = 0L
    @Volatile private var rearmSession: Long = -1L

    internal val currentSession: Long get() = sessionId

    /** The highest session that was told to stop; an older session stays stopped when a new one begins. */
    @Volatile private var stoppedUpTo: Long = -1L

    internal fun isStoppingFor(session: Long): Boolean = session <= stoppedUpTo

    /** Whether a delivery arriving now is the replacement a drain of the CURRENT session asked for. */
    internal fun routesToRearm(): Boolean = awaitingRearm && rearmSession == sessionId

    internal fun markAwaitingRearmForTest() { rearmSession = sessionId; awaitingRearm = true }

    /**
     * Where [onReceived] parks a re-armed capture for the supervisor to pick up.
     *
     * A parking slot rather than a rendezvous: the daemon delivers the replacement capture *during*
     * the call that asks for it, so the supervisor cannot yet be waiting. See [HandoffSlot].
     */
    private val rearmed = HandoffSlot<Rearm> { runCatching { it.cblk.close() } }

    private class Rearm(val binder: IBinder?, val cblk: ParcelFileDescriptor, val geometry: HandoffGeometry)

    /**
     * A rebuilt capture whose channel count differs from the recording's (review C117): the native drain writes its frames
     * into [writeFd], a pipe of its own, and [relay] converts them into the recording's pipe, which the encoder reads.
     */
    private class ConvertedSegment(val writeFd: Int, val pipe: HandoffPipeOwner, val relay: PcmChannelRelay) {

        /** Closes the segment's pipe and cancels its relay at once: the encoder must get end of file (see [stop]). */
        fun forceClose() {
            pipe.close()
            relay.cancel()
        }

        /** Ends the segment's pipe (unless native already did) and waits for the relay to pass everything on. */
        fun finish(cleanStop: Boolean): Boolean {
            if (cleanStop) pipe.nativeClosedIt()
            pipe.close()
            val done = relay.awaitDone(RELAY_DONE_MS)
            if (!done) {
                AppLogger.e(T, "channel conversion still running ${RELAY_DONE_MS}ms after its capture ended; cancelling it")
                relay.cancel() // closes its streams, which unblocks a read or a write that is waiting
                relay.awaitDone(RELAY_DONE_MS)
            }
            return done
        }

        companion object {
            /** Null when the pipe or relay could not be made; the recording then ends, said in the log. Nothing leaks on a throw. */
            fun open(recordingWriteFd: Int, fromChannels: Int, toChannels: Int, fromRate: Int, toRate: Int): ConvertedSegment? {
                var seg: Array<ParcelFileDescriptor>? = null
                var recordingEnd: ParcelFileDescriptor? = null
                var segWriteFd = -1
                var started = false
                try {
                    seg = ParcelFileDescriptor.createPipe() // [0]=read, [1]=write
                    // The relay writes into the recording's pipe through its OWN duplicate of the write end: it closes that,
                    // and the pipe's owner still closes the original once. The adopted wrapper must never close the original,
                    // whatever dup() does, so it is detached in a finally.
                    val tmp = ParcelFileDescriptor.adoptFd(recordingWriteFd)
                    try { recordingEnd = tmp.dup() } finally { tmp.detachFd() }
                    val ownEnd = recordingEnd
                    val writer = RetryingFdWriter.over(ownEnd.fileDescriptor) { ownEnd.close() }
                    val relay = PcmChannelRelay(ParcelFileDescriptor.AutoCloseInputStream(seg[0]), writer, fromChannels, toChannels, fromRate, toRate)
                    segWriteFd = seg[1].detachFd()
                    val fd = segWriteFd
                    relay.start()
                    started = true
                    return ConvertedSegment(fd, HandoffPipeOwner(fd) { ParcelFileDescriptor.adoptFd(it).close() }, relay)
                } catch (e: Throwable) {
                    AppLogger.e(T, "could not set up the channel conversion: ${e.message}", e)
                    return null
                } finally {
                    if (!started) {
                        // Anything made before the throw is closed here, once each.
                        if (segWriteFd >= 0) runCatching { ParcelFileDescriptor.adoptFd(segWriteFd).close() }
                        else runCatching { seg?.get(1)?.close() }
                        runCatching { seg?.get(0)?.close() }
                        runCatching { recordingEnd?.close() }
                    }
                }
            }
        }
    }

    /**
     * How many times one recording may rebuild its capture.
     *
     * Bounded so a track that is torn down the instant it is created cannot spin: each attempt costs a
     * daemon round-trip, and past a few the call is not being recorded in any useful sense anyway.
     * AudioRecord's own restoreRecord_l uses 3 for the same reason. Five here ([HandoffEarlyEnd.MAX_REARMS]), because each
     * rebuild now waits [HandoffEarlyEnd.REARM_BACKOFF_MS] first and a healthy segment gives the count back
     * ([HandoffEarlyEnd.rearmsAfterSegment]): on a OnePlus A16 three immediate rebuilds were spent in one second.
     */
    private const val MAX_REARMS = HandoffEarlyEnd.MAX_REARMS

    /** Granularity of the pause before a rebuild, so a stop is noticed within this. */
    private const val REARM_BACKOFF_STEP_MS = 50L

    /**
     * Describes the audio route for the always-on timeline at each invalidation. Set by the Application (this object
     * has no Context); null in unit tests.
     */
    @Volatile var routeDescriber: (() -> SafeLine)? = null

    /** How long to wait for the daemon's re-armed delivery before giving up on the recording. */
    private const val REARM_WAIT_MS = 4000L

    /** How long to wait for a channel-conversion relay to pass its last bytes on once its capture has ended. */
    private const val RELAY_DONE_MS = 3000L

    /** Below this, the ratio is dominated by start-up and rounding and says nothing useful. */
    private const val MIN_CHECKABLE_SECONDS = 5f

    /** Encoded/captured ratio treated as a whole recording; the shortfall below it is real loss. */
    private const val COMPLETE_ENOUGH = 0.90f

    /** True while a handoff capture is live in the app (survives daemon death). */
    @Volatile
    var isLive: Boolean = false
        private set

    /** Engine sets the output target BEFORE calling `IRecorderService.startHandoff`, so the push finds it. */
    fun begin(
        target: Target,
        requestRearm: (() -> Boolean)? = null,
        onEvent: ((SafeLine) -> Unit)? = null,
        onSnapshot: ((SafeLine) -> Unit)? = null,
        onCaptureEnded: ((SafeLine) -> Unit)? = null,
        callUp: (() -> Boolean?)? = null,
        stagingFile: java.io.File? = null,
        direct: DirectOutput? = null,
        takeover: TakeoverHooks? = null,
    ) {
        synchronized(stateLock) {
            sessionId++
            // Keep only the last few sessions' dropped-tail records (a late finish of the previous call may still take its own).
            tailBySession.keys.removeIf { it < sessionId - 2 }
            drainReported.removeIf { it < sessionId - 2 }
            drainStarted.removeIf { it < sessionId - 2 }
            // The session's own file, kept with its id: whoever stops this session later hands over exactly this file.
            sessionFile = stagingFile
            sessionDirect = direct
            sessionFileOwner = sessionId
        }
        awaitingRearm = false // a drain of the previous session may still be waiting; its delivery is not ours
        pending = target
        this.callUp = callUp
        this.requestRearm = requestRearm
        this.onEvent = onEvent
        this.onSnapshot = onSnapshot
        this.onCaptureEnded = onCaptureEnded
        this.takeoverHooks = takeover
        isLive = false
    }

    /** The engine's takeover hooks for the current session (G02-D2); null = no takeover, today's end. */
    @Volatile private var takeoverHooks: TakeoverHooks? = null

    /** The COMPOSITE source text of the K1 takeover this session was asked to make (G02-D3 §4.3); set with the segment-end flag, under [stateLock], for one session. */
    @Volatile private var compositeSourceFor: Pair<Long, String>? = null

    /**
     * K1 (G02-D3 design §4.3): ends THIS capture segment on purpose, so the recorder's composite takes the call over through #400's takeover with `source =` [compositeSource].
     * Set only through here, under [stateLock], for the CURRENT session that is not stopping and that has takeover hooks; anything else is refused (false) and nothing changes.
     * The native drain then reads no more, flushes within 1 s, keeps the pipe open and returns SEGMENT_END; the drain thread runs the takeover from there.
     */
    fun requestSegmentEnd(session: Long, compositeSource: String): Boolean = synchronized(stateLock) {
        val flag = stopFlag ?: return false
        if (!TakeoverSwitch.isOn() || session != sessionId || isStoppingFor(session) || flag.getInt(0) != 0 || takeoverHooks == null || takeoverTriedSession == session) return false
        compositeSourceFor = session to compositeSource
        flag.putInt(SEGMENT_END_OFFSET, 1)
        true
    }

    /** What the drain thread waits on during a takeover; [stopInternal] sets its STOP flag (design §3.2 step 5, L5). */
    @Volatile private var takeoverSignal: TakeoverSignal? = null

    /** The session whose one takeover was tried (the cap is one per call). */
    @Volatile private var takeoverTriedSession: Long = -1L

    /** True when [session]'s one takeover was tried (it printed the recorder's trace itself). */
    fun takeoverWasTried(session: Long): Boolean = session >= 0L && takeoverTriedSession == session

    /** CLOCK_BOOTTIME when the last native drain returned: the end of part 1's audio (design §3.2 step 6). */
    @Volatile private var lastDrainEndNs: Long = 0L

    /** Why the last rebuild gave nothing (the explicit cause of a SOURCE end, r3 L1). */
    @Volatile private var rebuildCause: EndCause = EndCause.REBUILD_REFUSED

    /** The recording's shape (what the encoder was built for), for a takeover's relay. */
    @Volatile private var recordingChannels: Int = 1
    @Volatile private var recordingRate: Int = 0

    /** The recording pipe's read end, NOT owned here (the encoder's stream owns it): dup'd only for a takeover's FIONREAD, never held. */
    @Volatile private var sinkReadEnd: ParcelFileDescriptor? = null

    /** The recording pipe's write fd (owned by the drain's [HandoffPipeOwner]) for the current drain, for the takeover relay's own dup. */
    @Volatile private var recordingWriteFdNow: Int = -1

    /** The leftover's first stop result, carried to the early-end line when a takeover already released the track (L5). */
    @Volatile private var firstStopAccepted: Boolean? = null

    /** When [held] was taken, for the log. */
    @Volatile private var heldSinceMs: Long = 0L

    /**
     * Drops a handoff capture this process still holds from a finished session, and says what was dropped (age, session);
     * null when nothing was held or nothing was released. Never touches a live session ([HandoffLeftover]). Called by the
     * stuck-microphone heal before it releases the recorder's own record, since the app's reference keeps the native track
     * alive however the recorder's side is released.
     */
    fun releaseLeftover(
        callActive: Boolean,
        nowMs: Long = android.os.SystemClock.elapsedRealtime(),
        stopJoinMs: Long = ENCODE_JOIN_MS,
        stopGraceMs: Long = ENCODE_GRACE_MS,
        betweenDecisionAndAct: (() -> Unit)? = null,
    ): LeftoverResult {
        // Decided on one session and one binder, taken together under the lock begin() and onReceived() hold when they change
        // them; acted on only if both are still the same (compare-and-clear), so a call that begins meanwhile is never hit.
        val seenSession: Long
        val seenBinder: IBinder?
        val seenFile: java.io.File?
        val seenDirect: DirectOutput?
        val holds: Boolean
        val decision: HandoffLeftover.Decision
        synchronized(stateLock) {
            seenSession = sessionId
            seenBinder = held
            seenFile = if (sessionFileOwner == sessionId) sessionFile else null
            seenDirect = if (sessionFileOwner == sessionId) sessionDirect else null
            holds = held != null || cblk != null
            decision = HandoffLeftover.decide(holds, isLive, isStopping, pending != null, callActive)
        }
        if (decision == HandoffLeftover.Decision.NOTHING_HELD) return LeftoverResult(null, false)
        val sessionArg = Arg.seq(seenSession)
        if (decision != HandoffLeftover.Decision.RELEASE && decision != HandoffLeftover.Decision.STOP_STALE_LIVE) {
            return LeftoverResult(
                "app holds a handoff capture of session $seenSession but it was left alone: $decision", false,
                noteLine = SafeLine.of(M.AS_LEFT_ALONE, sessionArg, Arg.code(decision)),
            )
        }
        runCatching { betweenDecisionAndAct?.invoke() }
        val age = if (heldSinceMs > 0) "${(nowMs - heldSinceMs) / 1000} s" else "an unknown time"
        val ageArg = if (heldSinceMs > 0) Arg.line(SafeLine.of(M.AS_AGE, Arg.seconds((nowMs - heldSinceMs) / 1000))) else Arg.line(SafeLine.of(M.AS_AGE_LONG))
        fun unchanged() = synchronized(stateLock) { sessionId == seenSession && held === seenBinder }
        if (!unchanged()) {
            return LeftoverResult(
                "app handoff capture of session $seenSession changed before it was released (a new session began); left alone", false,
                noteLine = SafeLine.of(M.AS_CHANGED_BEFORE_RELEASE_NEW, sessionArg),
            )
        }

        if (decision == HandoffLeftover.Decision.RELEASE) {
            synchronized(stateLock) {
                if (sessionId != seenSession || held !== seenBinder) {
                    return LeftoverResult(
                        "app handoff capture of session $seenSession changed before it was released; left alone", false,
                        noteLine = SafeLine.of(M.AS_CHANGED_BEFORE_RELEASE, sessionArg),
                    )
                }
                releaseRefs()
                isLive = false
            }
            return LeftoverResult(
                "app held a handoff capture of session $seenSession for $age after it ended; released", false,
                noteLine = SafeLine.of(M.AS_RELEASED, sessionArg, ageArg),
            )
        }
        // STOP_STALE_LIVE: no call signal and no recording notice, yet the session calls itself live: its drain is nobody's.
        // Its own stop() ends it (bounded by the join and grace below), then the capture is checked to really be gone.
        val finalised = stopIfSession(seenSession, stopJoinMs, stopGraceMs)
            ?: return LeftoverResult(
                "app handoff capture of session $seenSession changed before it was stopped (a new session began); left alone", false,
                noteLine = SafeLine.of(M.AS_CHANGED_BEFORE_STOP, sessionArg),
            )
        val gone = held == null && !isLive
        return if (finalised && gone) {
            LeftoverResult(
                "app handoff capture of session $seenSession was still running $age with no call signal; stopped by its own stop()", false,
                stoppedStaleLive = true, file = seenFile, direct = seenDirect,
                noteLine = SafeLine.of(M.AS_STOPPED, sessionArg, ageArg),
            )
        } else {
            LeftoverResult(
                "app handoff capture of session $seenSession is still running after its stop() " +
                    "(encoder did not finish=${!finalised}, still held=${held != null}, live=$isLive); the encoder did not finish or the capture was not released",
                true,
                stoppedStaleLive = true,
                file = seenFile,
                direct = seenDirect,
                noteLine = SafeLine.of(M.AS_STILL_RUNNING, sessionArg, Arg.flag(!finalised), Arg.flag(held != null), Arg.flag(isLive)),
            )
        }
    }

    /** What [releaseLeftover] did: [note] for the log (null when nothing was held), [captureStillRunning] when the heal must stop. */
    data class LeftoverResult(
        val note: String?,
        val captureStillRunning: Boolean,
        val stoppedStaleLive: Boolean = false,
        /** The stopped session's own staging file (only with [stoppedStaleLive]); null when the session had none. */
        val file: java.io.File? = null,
        /** The stopped session's file written straight into the user's folder (only with [stoppedStaleLive]); null when it had a staging file. */
        val direct: DirectOutput? = null,
        /** [note] as a typed line, built where the String is (BabApps #484 R3B): the heal logs this one; [note] stays for its other readers. */
        val noteLine: SafeLine? = null,
    )

    /** The staging file of session [sessionFileOwner], or null; read and written under [stateLock]. */
    private var sessionFile: java.io.File? = null
    private var sessionDirect: DirectOutput? = null
    private var sessionFileOwner: Long = -1L

    /** Taken wherever the held binder, cblk or session change, so [releaseLeftover] can compare and clear. */
    private val stateLock = Any()

    /** [stop] only when [session] is still the current one (decided and checked together under the lock); null when it is not. */
    fun stopIfSession(session: Long, joinMs: Long = ENCODE_JOIN_MS, graceMs: Long = ENCODE_GRACE_MS): Boolean? = stopInternal(session, joinMs, graceMs)

    /** Whether the app still holds a handed-off capture (the proxy or its ring); for the stuck-microphone check, which gates on a call itself. */
    fun holdsCapture(): Boolean = held != null || cblk != null

    internal fun bumpSessionForTest() { synchronized(stateLock) { sessionId++ } }

    internal fun setHeldForTest(binder: IBinder?, sinceMs: Long, live: Boolean, keepSession: Boolean = false) {
        held = binder; heldSinceMs = sinceMs; isLive = live
        // The receiver is process-wide state other tests also move: start from a session that was not told to stop.
        stoppedUpTo = -1L; pending = null
        if (!keepSession) synchronized(stateLock) { sessionFile = null; sessionDirect = null; sessionFileOwner = -1L }
    }

    /** Clears a pending/failed handoff without a live capture (used when establishment fails → fall back). */
    fun abort() {
        pending = null
        releaseRefs()
        isLive = false
    }

    /**
     * Push entry point (called from `RecorderBinderProvider` on a binder thread when the daemon delivers).
     * Holds the binder + cblk and starts the drain + encode into the pending target's output fd.
     */
    /** @return whether this delivery was TAKEN (sweep M4): false tells the recorder to let go of a capture nobody drains. */
    fun onReceived(binder: IBinder?, cblkFd: ParcelFileDescriptor?, frameCount: Int, sampleRate: Int, channels: Int): Boolean {
        val target = pending
        if (target == null) {
            AppLogger.w(T, "onReceived with no pending target — ignoring handoff")
            runCatching { cblkFd?.close() }
            return false
        }
        // A re-arm in flight: this delivery is a REPLACEMENT capture for the recording already running,
        // not a new one. Hand it to the supervisor, which resumes the existing pipe and encoder so the
        // output file continues rather than being finalised and restarted.
        if (routesToRearm()) {
            val fdNum = cblkFd?.fd ?: -1
            val geo = if (fdNum >= 0) HandoffGeometry.of(
                frameCount = frameCount, sampleRate = sampleRate, channels = channels,
                cblkSize = AudioHandoffNative.nativeAshmemSize(fdNum),
            ) else null
            val bad = if (geo == null) "missing cblk fd" else geo.validationError()
            if (cblkFd == null || geo == null || bad != null) {
                AppLogger.e(T, "re-armed handoff rejected ($bad) — the recording ends here")
                runCatching { cblkFd?.close() }
                return false
            }
            // Parked, not handed over. This runs on a binder thread serving the daemon, during the
            // very call the supervisor is still blocked in, so there is nobody to hand it to yet —
            // and waiting for one held this thread for four seconds and then closed a healthy
            // capture. Parking returns immediately and the supervisor collects it when it unblocks.
            if (rearmed.put(Rearm(binder, cblkFd, geo))) {
                AppLogger.i(T, "re-armed capture parked for the supervisor to collect")
                return true
            } else {
                // Only reachable if a previous attempt's capture is still parked, which `rebuild`
                // clears before asking. Closing is ours to do: `put` leaves ownership with us.
                AppLogger.e(T, "a re-armed capture is already waiting — closing this duplicate")
                runCatching { cblkFd.close() }
            }
            return false
        }
        // Idempotency: a spurious/duplicate delivery must NOT spin up a second drain+encode against the
        // same output fd (dual-writer corruption). Only the first delivery for this session captures.
        if (isLive) {
            AppLogger.w(T, "onReceived while already capturing — ignoring duplicate handoff")
            runCatching { cblkFd?.close() }
            return false
        }
        // Lazily load libaudiohandoff.so on the app side the first time a handoff actually arrives (the
        // native drain + ashmem-size calls need it). Idempotent.
        if (!AudioHandoffNative.ensureLoaded()) {
            AppLogger.e(T, "libaudiohandoff.so not available — cannot capture handoff")
            runCatching { cblkFd?.close() }
            return false
        }
        val cblkFdNum = cblkFd?.fd ?: -1
        val ping = runCatching { binder?.pingBinder() }.getOrNull()
        AppLogger.i(T, "handoff received ping(alive)=$ping cblkFd=$cblkFdNum frameCount=$frameCount rate=$sampleRate ch=$channels")

        // Validate the geometry BEFORE any native mmap/drain. The trusted daemon always sends valid
        // values; this rejects a malicious or corrupt payload that could drive an out-of-bounds native
        // read (frameCount/channels/cblk size are otherwise fed straight into pointer arithmetic).
        if (cblkFdNum < 0) { AppLogger.w(T, "handoff missing cblk fd — cannot capture"); runCatching { cblkFd?.close() }; return false }
        val geometry = HandoffGeometry.of(
            frameCount = frameCount,
            sampleRate = sampleRate,
            channels = channels,
            cblkSize = AudioHandoffNative.nativeAshmemSize(cblkFdNum),
        )
        geometry.validationError()?.let { reason ->
            AppLogger.w(T, "handoff rejected: $reason")
            runCatching { cblkFd?.close() }
            return false
        }

        // Validated — hold the refs (app keep-alive) and start the drain + encode into the target fd.
        synchronized(stateLock) { held = binder; cblk = cblkFd }
        heldSinceMs = android.os.SystemClock.elapsedRealtime()
        if (!startCapture(target, cblkFdNum, geometry)) {
            // The encoder would not open: nothing is live, so let go of what was delivered (stopping the track first, as
            // releaseRefs does) and leave isLive false; the engine falls back to the recorder's own capture (N2-006).
            synchronized(stateLock) { releaseRefs() }
            return false
        }
        snapshot(SafeLine.of(M.MICDIAG_LABEL_CAPTURE_OPEN))
        return true
    }

    /**
     * Ends the capture: flips the stop flag, waits for the encoder to finalise the container, releases refs.
     *
     * @return whether the container was finalised: the encoder thread finished within [joinMs], so its trailer is written.
     *   False means it is still writing; the caller must then neither close the output nor publish it (review C110).
     */
    fun stop(joinMs: Long = ENCODE_JOIN_MS, graceMs: Long = ENCODE_GRACE_MS): Boolean = stopInternal(null, joinMs, graceMs) ?: false

    /**
     * [stop], optionally only for [only]: the session is checked and told to stop in one step under [stateLock], so a
     * [begin] in between is never stopped. Null when [only] is no longer the current session (nothing was done).
     */
    private fun stopInternal(only: Long?, joinMs: Long, graceMs: Long): Boolean? {
        AppLogger.i(T, "stop requested")
        val stopStartedNanos = System.nanoTime()
        synchronized(stateLock) {
            if (only != null && sessionId != only) return null
            stoppedUpTo = sessionId
        }
        takeoverSignal?.set(TakeoverSignal.STOP) // a drain thread waiting in a takeover wakes at once (design §3.2 step 5)
        val flag = stopFlag
        flag?.putInt(0, 1) // drain exits within one poll cycle → closes writeFd → encoder hits EOF
        if (faults().has(com.baba.callvault.server.DebugFaults.Fault.DRAIN_ABANDON)) abandonFlush(flag)
        val enc = encodeThread
        runCatching { enc?.join(joinMs) }
        if (enc?.isAlive == true) {
            // The usual reason an encoder does not finish is a write end of its input that is still open, so it never reads
            // end of file. But native may still be in its final flush on the recording's pipe: closing that write end under
            // it is the double close of N2-030 (#257, #263). So native is asked to abandon the flush (it then closes the pipe
            // itself, its one owner), the drain thread is waited for, and only once it has returned are the write ends it
            // no longer uses closed. A drain that does not return keeps its descriptors: only the relay of a converted
            // segment, which native never owns, is cancelled.
            AppLogger.w(T, "handoff encoder still running after ${joinMs}ms; abandoning the native final flush and waiting for the drain")
            abandonFlush(flag)
            val drain = drainThread
            runCatching { drain?.join(DRAIN_JOIN_MS) }
            if (drain?.isAlive == true) {
                AppLogger.e(T, "the native drain did not return ${DRAIN_JOIN_MS}ms after the abandon; its write end is left to it")
                runCatching { activeRelayCancel?.invoke() }.onFailure { AppLogger.w(T, "cancelling the conversion relay at stop failed: ${it.message}") }
            } else {
                runCatching { activeTeardown?.invoke() }.onFailure { AppLogger.w(T, "closing the pipes at stop failed: ${it.message}") }
            }
            runCatching { enc.join(graceMs) }
        }
        // The drain reports its stats (a dropped end of call) just after it closes the pipe: wait for it, bounded at 3 s and never
        // past this stop's main-thread bound (round 3, N2). TIMEOUT MEANING: the dropped tail is UNKNOWN (never 0) for this session.
        val stoppedSession = sessionId
        val drain = drainThread
        val spentMs = (System.nanoTime() - stopStartedNanos) / 1_000_000L
        val budget = minOf(drainJoinMsForTest ?: DRAIN_REPORT_JOIN_MS, (STOP_MAIN_BOUND_MS - spentMs).coerceAtLeast(0L))
        if (drain != null && drain.isAlive) {
            runCatching { drain.join(budget) }
            if (drain.isAlive) tailBySession.putIfAbsent(stoppedSession, DROPPED_TAIL_UNKNOWN)
        } else if (drain == null && stoppedSession in drainStarted && stoppedSession !in drainReported && tailBySession[stoppedSession] == null) {
            // Round 4 (L2): the drain ran but its reference was already cleared (an early end released it); its report may be a
            // moment away. Waited for within the same bound instead of answering UNKNOWN at once.
            val deadline = System.nanoTime() + budget * 1_000_000L
            while (stoppedSession !in drainReported && tailBySession[stoppedSession] == null && System.nanoTime() < deadline) {
                try { Thread.sleep(10L) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); break }
            }
        }
        val finalised = enc?.isAlive != true
        if (!finalised) encoderRef?.publishOutputs = false // a late encoder must not publish into a newer call's holders
        synchronized(this) {
            lateEncoder = if (finalised) null else enc
            lateResult = if (finalised) null else encodeTask
            finishedResult = if (finalised) encodeTask?.let { t -> runCatching { t.get(0, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull() } else null
        }
        if (!finalised) {
            // The encoder didn't finish flushing/finalising the container in time (expected only under severe load;
            // normal finalise is sub-second). The engine is told, and leaves the file for the rescue worker.
            AppLogger.e(T, "handoff encoder still running after ${joinMs}ms — the file is left open for it to finish, not published now")
        }
        reportCompleteness()
        synchronized(stateLock) {
            // A session that began meanwhile (only for a stop aimed at one session) keeps its own state.
            if (only == null || sessionId == only) {
                releaseRefs()
                isLive = false
                pending = null
            }
        }
        return finalised
    }

    /**
     * True from the moment [stop] is called until the next [begin]: a capture that ends now is the call ending, not an early
     * end (a normal hang-up can invalidate the track before the stop flag is seen; review C33).
     */
    val isStopping: Boolean get() = isStoppingFor(sessionId)

    /** The encoder a [stop] gave up waiting for, until the caller takes it (review C110). */
    @Volatile private var lateEncoder: Thread? = null

    /** The encoder thread the last [stop] found still running, once; null when it had finished or was already taken. */
    @Synchronized
    fun takeLateEncoder(): Thread? = lateEncoder.also { lateEncoder = null }

    /** That late encoder's result, to read once it has ended (BabApps #432, §2b); null when there was none. Taken once. */
    @Volatile private var lateResult: java.util.concurrent.Future<HandoffEncoder.Result>? = null

    @Synchronized
    fun takeLateResult(): java.util.concurrent.Future<HandoffEncoder.Result>? = lateResult.also { lateResult = null }

    /** The result of an encoder that finished within the last [stop]; null when it was late, threw, or there was none. Taken once. */
    @Volatile private var finishedResult: HandoffEncoder.Result? = null

    @Synchronized
    fun takeFinishedResult(): HandoffEncoder.Result? = finishedResult.also { finishedResult = null }

    /** The encoder thread, when a stop threw before it could say whether it finished (N2-056). */
    fun encoderThreadIfAlive(): Thread? = encodeThread?.takeIf { it.isAlive }

    /** The encoder's result task, for the same case. */
    fun encoderResultTask(): java.util.concurrent.Future<HandoffEncoder.Result>? = encodeTask

    /** The encoder's task (its [HandoffEncoder.Result]); set with [encodeThread]. */
    @Volatile private var encodeTask: java.util.concurrent.FutureTask<HandoffEncoder.Result>? = null

    /** Cancels a converted segment's relay (its fds are never native's), for a stop whose drain does not return. */
    @Volatile private var activeRelayCancel: (() -> Unit)? = null

    private fun abandonFlush(flag: ByteBuffer?) {
        if (flag != null && flag.capacity() >= ABANDON_FLUSH_OFFSET + 4) flag.putInt(ABANDON_FLUSH_OFFSET, 1)
    }

    private fun faults(): com.baba.callvault.server.DebugFaults.Set = runCatching { com.baba.callvault.server.DebugFaults.current() }
        .getOrDefault(com.baba.callvault.server.DebugFaults.NONE)

    /** Closes every write end of the encoder's input (the recording's pipe, a converted segment's pipe and relay). */
    @Volatile private var activeTeardown: (() -> Unit)? = null

    /** Clears the teardown only if it is still [own]: a newer call may have set its own since (compare-and-clear). */
    @Synchronized
    internal fun clearTeardownIf(own: () -> Unit) { if (activeTeardown === own) activeTeardown = null }

    /**
     * A replacement capture that arrived for an earlier recording is nobody's: stop its track, close its ring and let go of the
     * binder, exactly as a replaced capture is, so neither the microphone app-op nor the input stays held.
     */
    internal fun discardStaleRearm(binder: IBinder?, closeCblk: () -> Unit, stopTrack: (IBinder) -> Unit, releaseProxy: (IBinder) -> Unit) {
        binder?.let { runCatching { stopTrack(it) } }
        runCatching { closeCblk() }
        binder?.let { runCatching { releaseProxy(it) } }
    }

    internal fun hasTeardownForTest(): Boolean = activeTeardown != null

    internal fun setActiveTeardownForTest(teardown: (() -> Unit)?) { activeTeardown = teardown }

    internal fun setEncoderForTest(e: HandoffEncoder?) { encoderRef = e }

    /** Test hook: stands in for the encoder thread that [stop] waits for. */
    internal fun setEncodeThreadForTest(thread: Thread?) { encodeThread = thread }

    /** Test hooks: the drain thread [stop] waits for, and the stop buffer it signals. */
    internal fun setDrainThreadForTest(thread: Thread?) { drainThread = thread }

    /** Test hook: the bound on the encoder's open. */
    @Volatile internal var prepareBoundMsForTest: Long? = null

    /**
     * How long the encoder's open may take on the binder thread that delivers the capture (round 2, M2). TIMEOUT MEANING: a
     * refusal: the pipe ends are closed here, once, the encoder is abandoned (its late open releases itself and never creates a
     * muxer on the output), and the call records through the recorder.
     */
    private const val PREPARE_BOUND_MS = 3_000L

    /** A dropped tail that could not be known (the drain had not reported): never read as 0 (round 3, N2). */
    const val DROPPED_TAIL_UNKNOWN = -1L

    /** How long stop() waits for the drain to report, at most (and never past [STOP_MAIN_BOUND_MS] in all). */
    private const val DRAIN_REPORT_JOIN_MS = 3_000L
    @Volatile internal var drainJoinMsForTest: Long? = null

    /** Per session: the dropped tail in ms, or [DROPPED_TAIL_UNKNOWN]; and whether that session's drain has reported. */
    private val tailBySession = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    private val drainReported = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    /** Sessions whose drain was started: only those have a report to wait for (round 4). */
    private val drainStarted = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    internal fun markDrainStartedForTest(session: Long) { drainStarted += session }

    internal fun noteDroppedTailForTest(session: Long, ms: Long) { addTail(session, ms); drainReported += session }

    private fun addTail(session: Long, ms: Long) { tailBySession.compute(session) { _, old -> if (old == null || old < 0L) ms else old + ms } }

    private fun noteDrainReported(session: Long) { drainReported += session }

    /**
     * Session [session]'s dropped tail, once: ms, 0 when none, or [DROPPED_TAIL_UNKNOWN] when its drain has not reported within
     * [waitForDrainMs] (bounded; off main only when > 0). Another session's value is never returned.
     */
    fun takeDroppedTailMs(session: Long, waitForDrainMs: Long = 0L): Long {
        val deadline = System.nanoTime() + waitForDrainMs * 1_000_000L
        while (session !in drainReported && tailBySession[session] == null && System.nanoTime() < deadline) {
            try { Thread.sleep(20L) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); break }
        }
        val v = tailBySession.remove(session)
        val reported = drainReported.remove(session)
        return when {
            v != null -> v
            reported -> 0L
            else -> DROPPED_TAIL_UNKNOWN
        }
    }

    internal fun setEncodeTaskForTest(task: java.util.concurrent.FutureTask<HandoffEncoder.Result>?) { encodeTask = task }
    internal fun setStopFlagForTest(flag: ByteBuffer?) { stopFlag = flag }

    private fun releaseRefs() {
        val binder = held
        held = null

        // Stop the track BEFORE dropping the last reference to it, and this is load-bearing.
        //
        // In the normal flow the daemon's stopHandoff already called stop() on its own AudioRecord.
        // But when the daemon has DIED mid-call — the case the handoff exists for — nothing ever
        // does, and the track is then destroyed purely by our reference going away. That route runs
        // AudioPolicyService::releaseInput(), which clears the client WITHOUT calling
        // finishRecording(); only stopInput() finishes it. The microphone app-op therefore stays
        // started forever, under uid 2000, owned by no living process — a green "Shell is using the
        // microphone" dot that nothing can clear, not even restarting the daemon.
        //
        // It is invisible in every log we collect: dumpsys audio's record-activity section tracks
        // recording CONFIGURATIONS, not ops, so the phone honestly reports "no capture left open"
        // while the indicator stays lit. See docs/dev-notes/2026-09-03-shell-mic-open-first-evidence.md.
        //
        // Stopping here is safe in BOTH flows: stopping an already-stopped track is a no-op, and by
        // this point the drain has ended and the encoder has been joined, so no audio is lost.
        if (binder != null) {
            val accepted = HeldRecordControl.stop(binder)
            AppLogger.i(T, "handoff track stop() before release: accepted=$accepted (finishes the mic app-op)")
        }

        runCatching { cblk?.close() }
        cblk = null
        stopFlag = null
        encodeThread = null
        encodeTask = null
        drainThread = null
        // Only a weak ref goes to the background thread: a strong one there would keep the proxy alive.
        if (binder != null) forceReleaseCaptureInput(java.lang.ref.WeakReference(binder))
    }

    /**
     * Drops the handed-off capture for real.
     *
     * The `IAudioRecord` is kept alive purely by THIS process's binder REFCOUNT — that is precisely what
     * makes the capture survive the daemon's death. Nulling [held] is therefore NOT enough: the native
     * ref is only released when the `BinderProxy` is finalized, so without a collection the RecordTrack
     * stays alive and keeps the (exclusive) VOICE_CALL input open — silently starving the NEXT recording,
     * which then produces an empty file.
     *
     * In the normal flow the daemon's `stopHandoff` stops its own track and frees the input; but when the
     * daemon has DIED — the case this whole feature exists for — nothing else can release it. So force a
     * collection here, off the caller's thread (this runs once per recording, at call end).
     */
    private fun forceReleaseCaptureInput(proxy: java.lang.ref.WeakReference<IBinder>) {
        Thread {
            // Log the outcome, not the attempt: "released" only when the proxy is really gone.
            if (ProxyCollector.collect(proxy)) {
                AppLogger.i(T, "handoff capture input released (IAudioRecord proxy collected)")
            } else {
                AppLogger.w(T, "handoff capture input NOT released: the IAudioRecord proxy is still reachable after gc")
            }
        }.apply { isDaemon = true; name = "cv-handoff-release" }.start()
    }

    /**
     * Wires the native cblk drain to [HandoffEncoder] through a pipe: native writes ordered interleaved
     * PCM to the pipe (its write end is detached to native ownership, close()=EOF), the encoder reads the
     * pipe, downmixes if asked, and muxes into [Target.outputFd]. The output fd is NOT closed here — the
     * engine owns its lifecycle and closes it after [stop] (once the container trailer is written).
     */
    private fun startCapture(target: Target, cblkFdNum: Int, geometry: HandoffGeometry): Boolean {
        val pipe = ParcelFileDescriptor.createPipe() // [0]=read, [1]=write
        val input = ParcelFileDescriptor.AutoCloseInputStream(pipe[0])
        sinkReadEnd = pipe[0]
        val enc = HandoffEncoder(
            pcmIn = input,
            outFd = target.outputFd,
            sampleRate = geometry.sampleRate,
            captureChannels = geometry.channels,
            downmixToMono = target.downmixToMono,
            mime = target.mime,
            muxerFormat = target.muxerFormat,
            bitRate = target.bitRate,
            journal = target.journal,
            captureSessionId = target.captureSessionId,
            shapeCounting = { takeoverHooks?.countState?.invoke()?.let { it == CountState.COUNT } ?: true },
        )
        // The codec and the muxer are opened HERE, on this thread, before the capture is called live (N2-006, #266). A refusal
        // closes both pipe ends and returns false: the engine then records the call through the recorder, and the native drain
        // never starts staging audio for a reader that does not exist.
        val bound = prepareBoundMsForTest ?: PREPARE_BOUND_MS
        val answer = com.baba.callvault.integrations.adb.BoundedCall.run(com.baba.callvault.integrations.adb.BoundedName.HANDOFF_PREPARE, bound) { enc.prepare(); true }
        val opened: Result<Boolean> = when (answer) {
            is com.baba.callvault.integrations.adb.BoundedResult.Done -> Result.success(true)
            is com.baba.callvault.integrations.adb.BoundedResult.Threw -> Result.failure(answer.error)
            else -> {
                // TimedOut or Busy (an earlier open still hung): a refusal. The late open releases what it opens itself.
                enc.abandon()
                Result.failure(java.util.concurrent.TimeoutException("the encoder open took more than $bound ms"))
            }
        }
        if (opened.isFailure) {
            val why = opened.exceptionOrNull()
            AppLogger.e(T, "handoff encoder would not open; the call records through the recorder instead: ${why?.message}", why)
            runCatching { input.close() }
            runCatching { pipe[1].close() }
            runCatching { onEvent?.invoke(SafeLine.of(L.HO_ENCODER_NO_OPEN, why?.let { Arg.cls(it) } ?: Arg.line(SafeLine.of(M.MICDIAG_PS_NONE)))) }
            return false
        }
        val flag = ByteBuffer.allocateDirect(12).order(ByteOrder.nativeOrder()) // [0]=stop, [1]=abandon the final flush, [2]=end this segment only (G02-D3 K1)
        stopFlag = flag
        val writeFd = pipe[1].detachFd()             // ownership → native (closes on a clean stop); else HandoffPipeOwner (EOF either way)
        AppLogger.i(T, "handoff capture → SAF fd (pipe writeFd=$writeFd frameSize=${geometry.frameSize} rate=${geometry.sampleRate} ch=${geometry.channels})")

        captureStartedAtMs = System.currentTimeMillis()
        encoderRef = enc
        val task = java.util.concurrent.FutureTask { enc.encodeBlocking() }
        encodeTask = task
        val encoder = Thread {
            task.run()
            runCatching { task.get(0, java.util.concurrent.TimeUnit.MILLISECONDS) }
                .onSuccess { AppLogger.i(T, "handoff encode DONE (confirmed=${it.confirmed})") }
                .onFailure {
                    // ERROR, not WARN: if the encoder dies the pipe's reader is gone, the drain's next
                    // write fails, and the recording stops there — silently, mid-call. This used to be the
                    // one line standing between a lost conversation and knowing why.
                    val cause = (it as? java.util.concurrent.ExecutionException)?.cause ?: it
                    AppLogger.e(T, "handoff encode FAILED — the recording stops here: ${cause.message}", cause)
                }
        }.apply { isDaemon = true; name = "cv-handoff-encode" }
        encodeThread = encoder
        encoder.start()

        val session = sessionId
        val ask = requestRearm
        val drain = Thread { superviseDrain(cblkFdNum, geometry, writeFd, flag, session, ask) }
            .apply { isDaemon = true; name = "cv-handoff-drain" }
        drainThread = drain
        drainStarted += session
        drain.start()

        isLive = true
        return true
    }

    /** Test hook: runs [startCapture] as [onReceived] would, without the native library. */
    internal fun startCaptureForTest(target: Target, geometry: HandoffGeometry): Boolean {
        pending = target
        return startCapture(target, -1, geometry)
    }

    /**
     * Drains, and rebuilds the capture when the platform takes it away mid-call.
     *
     * **Why this loop exists.** AudioFlinger invalidates a record track on route changes, input
     * preemption and audioserver restarts. An ordinary `AudioRecord` never notices: `obtainBuffer()`
     * sees the dead track and calls `restoreRecord_l()`, which recreates it — preserving position,
     * retrying three times — and recording continues. The handoff deliberately bypasses `AudioRecord`
     * to drain the control block directly, and in doing so gave that recovery up. The result was
     * measured in the field on 2026-09-04: a 710-second call whose drain ended after 1.06 s produced a
     * 2511-byte file, with nothing in the app noticing. This restores parity.
     *
     * The pipe and the encoder are deliberately kept alive across a rebuild, so the output file
     * continues rather than being finalised and restarted. The audio buffered when the track died is
     * unrecoverable — AOSP's own restore loses it too — so a seam of a few hundred milliseconds
     * remains. That is the difference between a whole recording and losing the rest of the call.
     */
    private fun superviseDrain(
        firstCblkFd: Int,
        firstGeometry: HandoffGeometry,
        writeFd: Int,
        flag: ByteBuffer,
        session: Long,
        ask: (() -> Boolean)?,
    ) {
        val pipe = HandoffPipeOwner(writeFd) { ParcelFileDescriptor.adoptFd(it).close() }
        try {
            drainAndRebuild(firstCblkFd, firstGeometry, writeFd, flag, pipe, session, ask)
        } finally {
            // The single close of the write end (review C116), whichever way the loop ended, an exception included.
            pipe.close()
            noteDrainReported(session) // the stats of every segment are in by now (round 3, N2)
        }
    }

    private fun drainAndRebuild(
        firstCblkFd: Int,
        firstGeometry: HandoffGeometry,
        writeFd: Int,
        flag: ByteBuffer,
        pipe: HandoffPipeOwner,
        session: Long,
        ask: (() -> Boolean)?,
    ) {
        var cblkFdNum = firstCblkFd
        var geometry = firstGeometry
        var rearms = 0

        val stats = ByteBuffer.allocateDirect(AudioHandoffNative.STATS_BYTES).order(ByteOrder.nativeOrder())

        // What the encoder was built for; a capture rebuilt in another shape is converted to this (review C117).
        val targetChannels = firstGeometry.channels
        recordingChannels = targetChannels
        recordingRate = firstGeometry.sampleRate
        recordingWriteFdNow = writeFd
        var segment: ConvertedSegment? = null
        val ownTeardown: () -> Unit = { segment?.forceClose(); pipe.close() }
        activeTeardown = ownTeardown
        val ownRelayCancel: () -> Unit = { segment?.relay?.cancel() }
        activeRelayCancel = ownRelayCancel
        try {
            while (true) {
                // A drain that returns before it fills the stats (a failed mmap) must not be read as the last segment's numbers.
                for (i in 0 until AudioHandoffNative.STATS_BYTES step Long.SIZE_BYTES) stats.putLong(i, 0L)
                val code = runCatching {
                    AudioHandoffNative.nativeDrainToPipe(
                        cblkFdNum, geometry.cblkSize, geometry.wrapFrames, geometry.dataOff,
                        geometry.frameSize, HandoffGeometry.GUARD_FRAMES, segment?.writeFd ?: writeFd, flag, MAX_SECONDS,
                        // Always keep it open on an abnormal exit: native closes it only on a clean stop, and every other
                        // end is closed once by [pipe]. Passing false on the last rebuild had native close it and then
                        // Kotlin close the same number again (review C116).
                        true,
                        stats,
                        geometry.sampleRate * geometry.frameSize * STAGE_CAP_SECONDS,
                    )
                }.onFailure {
                    // ERROR with the throwable: an UnsatisfiedLinkError here means no audio at all, and its
                    // message alone says nothing useful.
                    AppLogger.e(T, "handoff drain threw — the recording stops here: ${it.message}", it)
                }.getOrNull()
                lastDrainEndNs = android.os.SystemClock.elapsedRealtimeNanos() // the end of this segment's audio, for a takeover's first gap

                val exit = AudioHandoffNative.DrainExit.of(code ?: -1)
                // Native closed the recording's own pipe on a clean stop: say so BEFORE anything below that can throw, or the
                // outer finally closes the same descriptor number again.
                if (exit.isClean || exit == AudioHandoffNative.DrainExit.SEGMENT_CLOSED) (segment?.pipe ?: pipe).nativeClosedIt()
                val s = AudioHandoffNative.DrainStats.read(stats)
                // The final flush (only at a stop: exit STOPPED) left bytes unwritten, abandoned or on a broken pipe: the end of the call
                // was not saved (round 2 B1-3, round 3 N2/L3). Kept for THIS session only.
                // A segment end that gave up on its flush (r5, Kotlin H1) dropped audio too: told the same way, so the gap the takeover reports is not understated.
                val segmentEndLike = exit == AudioHandoffNative.DrainExit.SEGMENT_END || exit == AudioHandoffNative.DrainExit.SEGMENT_CLOSED
                if ((exit.isClean || segmentEndLike) && s.unwrittenBytes > 0L) {
                    val ms = s.droppedTailMs(geometry.sampleRate, geometry.frameSize)
                    if (exit.isClean) addTail(session, ms)
                    AppLogger.e(T, "handoff final flush: ${s.unwrittenBytes} bytes (${ms} ms) of the end of the call were not saved")
                }
                // Everything the native side knows, in the log that survives an export. Ring overrun is
                // called out separately because it loses audio WITHOUT ending the drain: the encoder
                // inserts no silence, so the timeline compresses and the file just comes out short.
                if (s.hasLoss) {
                    AppLogger.e(T, "drain segment LOST AUDIO: $s — the file is short by roughly that much")
                } else {
                    AppLogger.i(T, "drain segment: $s")
                }
                // The converted segment's pipe is drained to its end first, so everything it holds reaches the
                // recording's pipe before anything else is written there.
                val converted = segment
                segment = null
                val relayDone = converted?.finish(cleanStop = exit.isClean) ?: true
                if (exit.isClean) {
                    AppLogger.i(T, "handoff drain ended: ${exit.label}")
                    if (converted == null) pipe.nativeClosedIt() // native closed the recording's own pipe on this clean stop
                    return
                }
                if (!relayDone) {
                    AppLogger.e(T, "the channel conversion did not finish; the recording ends here")
                    endCaptureAndRelease(exit, HandoffEarlyEnd.Outcome.REBUILD_FAILED, rearms, session, EndCause.RELAY_NOT_DONE)
                    return
                }
                // A segment that ran healthily gives its rebuilds back (review C116); a drain that threw has no numbers.
                if (code != null) rearms = HandoffEarlyEnd.rearmsAfterSegment(rearms, s.elapsedMs)

                // K1 (G02-D3): the segment was ended on purpose. Its audio ends at the last frame the drain READ (when native could say), the pipe is still open and the recorder's
                // composite takes the call over; a stop that landed meanwhile, or any refusal, ends exactly as a source end does today.
                // The pipe was closed by native (a partial frame it could not complete): there is no stream to continue in, so it ends as a broken pipe does, loudly, and the takeover is not tried.
                if (exit == AudioHandoffNative.DrainExit.SEGMENT_CLOSED) {
                    AppLogger.e(T, "segment end: half a frame could not be completed and the pipe was closed; the recording ends here")
                    endCaptureAndRelease(exit, HandoffEarlyEnd.Outcome.BUDGET_SPENT, rearms, session, EndCause.PIPE_BROKEN)
                    return
                }
                if (exit == AudioHandoffNative.DrainExit.SEGMENT_END) {
                    // The gap starts where the FILE'S audio ends: the last frame read, less what was staged and dropped at the flush bound (design §4.3).
                    if (s.lastReadBoottimeNs > 0L) lastDrainEndNs = s.lastReadBoottimeNs - s.droppedTailMs(geometry.sampleRate, geometry.frameSize) * 1_000_000L
                    endCaptureAndRelease(exit, HandoffEarlyEnd.Outcome.BUDGET_SPENT, rearms, session, EndCause.SEGMENT_END)
                    return
                }

                // Abnormal. Say so in the app's own log — the native side's identical message goes only to
                // logcat, whose ring rotates long before a user exports a report.
                AppLogger.e(T, "handoff drain ended EARLY after ${geometry.sampleRate}Hz capture: ${exit.label}")
                if (exit == AudioHandoffNative.DrainExit.INVALIDATED) snapshot(SafeLine.of(M.MICDIAG_LABEL_INVALIDATED))
                // Where the call audio was routed when the platform took the capture away (a Bluetooth watch or a speaker
                // switch is the suspected trigger). Always-on, so it reaches a report with debug logging off (BabApps item 104).
                reportInvalidationRoute(s.elapsedMs)

                // A reader that is gone (PIPE_BROKEN, a dead encoder) or stuck (STAGE_FULL) cannot be fed by a rebuild (N2-148).
                val outcome = HandoffEarlyEnd.decide(
                    code == null, rearms, MAX_REARMS, flag.getInt(0) != 0,
                    exit = exit, encoderAlive = encodeThread?.isAlive == true,
                )
                if (outcome.endsRecording) {
                    AppLogger.e(
                        T,
                        "not rebuilding the capture (attempts=$rearms/$MAX_REARMS): the recording ends " +
                            "here and the rest of the call is NOT in the file"
                    )
                    // Stop claiming to be recording. Until this line the drain could die and every other
                    // part of the app carried on saying "recording" — the notification, the service, the
                    // engine — for the rest of the call. That is how a 710-second call came back as 1.06
                    // seconds with nothing amiss on screen.
                    // Stop, close and collect the last invalidated track, before the pipe is closed and the encoder
                    // finishes; left to the end of the call it was torn down late and unsafely (BabApps item 104).
                    endCaptureAndRelease(exit, outcome, rearms, session, TakeoverClass.causeOfDecision(exit, encodeThread?.isAlive == true))
                    return
                }
                // A stop that landed while we were between drains: not a failure, just the end.
                if (outcome == HandoffEarlyEnd.Outcome.STOP_REQUESTED) {
                    AppLogger.i(T, "stop requested during rebuild — ending normally")
                    return
                }

                // Pause only inside a burst; the first rebuild after a healthy segment is immediate (review M4).
                val pauseMs = HandoffEarlyEnd.backoffBeforeRebuildMs(rearms, s.elapsedMs)
                rearms++
                AppLogger.w(T, "rebuilding the capture, attempt $rearms/$MAX_REARMS after ${pauseMs}ms (call is still up)")
                // Let the audio route that invalidated the capture settle before asking for the next one: four
                // rebuilds in one second were all spent before it had (BabApps item 104).
                if (!pauseBeforeRebuild(flag, session, pauseMs)) {
                    AppLogger.i(T, "stop requested during back-off — ending normally")
                    return
                }
                val next = rebuild(session, ask)
                if (next != null && session != sessionId) {
                    // A new call began while this drain waited for its replacement: that capture is nobody's now.
                    AppLogger.w(T, "a replacement capture arrived for an earlier recording; closing it, the current recording is not affected")
                    discardStaleRearm(
                        next.binder, { next.cblk.close() },
                        { HeldRecordControl.stop(it) },
                        { forceReleaseCaptureInput(java.lang.ref.WeakReference(it)) },
                    )
                    return
                }
                if (next == null && (isStoppingFor(session) || flag.getInt(0) != 0)) {
                    // The rebuild failed because the call is over (no call to capture): the hang-up, not a failure.
                    AppLogger.i(T, "rebuild failed after a stop was requested — ending normally")
                    return
                }
                if (next == null) {
                    AppLogger.e(T, "capture rebuild failed — the recording ends here")
                    endCaptureAndRelease(exit, HandoffEarlyEnd.Outcome.REBUILD_FAILED, rearms, session, rebuildCause)
                    return
                }
                // Let go of the dead track only once its replacement is in hand, so a failed rebuild does
                // not also throw away the reference that keeps the app's claim on the old one.
                var oldHeld = held
                val oldCblk = cblk
                synchronized(stateLock) { held = next.binder; cblk = next.cblk }
                // STOP the invalidated track before dropping it, for the reason spelled out in
                // [releaseRefs]: letting the last reference go runs releaseInput() without
                // finishRecording(), and only stopInput() finishes the microphone app-op. That fix was made
                // for the end-of-call path and this rebuild reintroduced the same leak — with evidence
                // (2026-09-07, the tester's phone): capture#1 was invalidated 0.79 s into a call, rebuilt as
                // capture#2, and five minutes after the call ended the phone still reported
                // `uid=2000 op=RECORD_AUDIO running since +5m4s` — the age of capture#1, not of the
                // recording, which finished clean. The green dot never went out.
                //
                // Whether AudioFlinger accepts a stop on an already-invalidated track is the one thing we
                // cannot know from here, so the result is logged: `accepted=` answers it in the next report.
                if (oldHeld != null) {
                    val accepted = HeldRecordControl.stop(oldHeld)
                    AppLogger.i(T, "invalidated track stop() before rebuild: accepted=$accepted (finishes the mic app-op)")
                    // The op's state right after the stop and again 2 s later: does the stop finish it, or does it linger?
                    snapshot(SafeLine.of(M.MICDIAG_LABEL_INVALIDATED_STOPPED, Arg.flag(accepted)))
                    Thread {
                        runCatching { Thread.sleep(2_000) }
                        snapshot(SafeLine.of(M.MICDIAG_LABEL_INVALIDATED_PLUS_2S))
                    }.apply { isDaemon = true; name = "cv-mic-diag-later"; priority = Thread.MIN_PRIORITY }.start()
                }
                runCatching { oldCblk?.close() }
                // The old BinderProxy still holds the native ref until it is collected — same reason
                // [forceReleaseCaptureInput] exists at end of call.
                if (oldHeld != null) forceReleaseCaptureInput(java.lang.ref.WeakReference(oldHeld))
                oldHeld = null // this loop's frame lives for the whole call: it must not keep the old proxy reachable (G02-D2 fix review L)
                cblkFdNum = next.cblk.fd
                geometry = next.geometry
                if (geometry.channels != targetChannels || geometry.sampleRate != firstGeometry.sampleRate) {
                    segment = ConvertedSegment.open(writeFd, geometry.channels, targetChannels, geometry.sampleRate, firstGeometry.sampleRate)
                    if (segment == null) {
                        endCaptureAndRelease(exit, HandoffEarlyEnd.Outcome.REBUILD_FAILED, rearms, session, EndCause.CONVERT_OPEN)
                        return
                    }
                    AppLogger.w(T, "capture rebuilt as ${geometry.channels} ch / ${geometry.sampleRate} Hz, not $targetChannels ch / ${firstGeometry.sampleRate} Hz: converting it so the recording keeps its shape and speed")
                }
                AppLogger.i(T, "capture rebuilt (cblkFd=$cblkFdNum ch=${geometry.channels} rate=${geometry.sampleRate}) — recording continues")
            }
        } finally {
            segment?.finish(cleanStop = false)
            // Only this drain's own teardown: a newer call may have set its own since (compare, then clear).
            clearTeardownIf(ownTeardown)
            synchronized(this) { if (activeRelayCancel === ownRelayCancel) activeRelayCancel = null }
        }
    }

    /**
     * The capture is over for good while the call may still be up (rebuild budget spent, or a rebuild failed).
     *
     * One place for what both terminal branches must do, in this order: stop claiming to be live; forget the target, so a
     * delivery that arrives late finds nothing to start a second capture into the same output (review C135); stop the
     * held track and write the always-on line; then tell the engine, which stops saying "recording" (review C33). The
     * listener is the engine's and may throw: that must not cost the rest of the teardown. The pipe is closed by the
     * caller, which owns its fd.
     */
    internal fun captureEndedForGood(exit: AudioHandoffNative.DrainExit, outcome: HandoffEarlyEnd.Outcome, rearms: Int, session: Long = sessionId) {
        if (session != sessionId) {
            // A drain of an earlier recording: this receiver now serves another call and none of it is this drain's to end.
            AppLogger.i(T, "capture of an earlier recording ended (${exit.label}); the current recording is not affected")
            return
        }
        if (isStopping) {
            // The call is being ended by the user or the hang-up; the track going away with it is the normal end.
            AppLogger.i(T, "capture ended while stopping (${exit.label}): a normal end, not reported as an early end")
            return
        }
        isLive = false
        pending = null
        val line = endHeldTrackNow(exit, outcome, rearms)
        runCatching { onCaptureEnded?.invoke(line) }
            .onFailure { AppLogger.w(T, "the engine's capture-ended listener failed: ${it.message}") }
    }

    /**
     * The recording has ended while the call is still up: stop the held track NOW, not at the end of the call.
     *
     * Left started, the track keeps the shell's RECORD_AUDIO app-op running — the green dot — for as long as the call
     * lasts, and past it when the daemon is gone (Pixel 8, Android 17: capture ended after 3 s, op still running
     * afterwards). Stopping an already-invalidated track may be refused; `accepted=` records which. The references are
     * left for [releaseRefs] at the end of the call, which stops again harmlessly. Also writes the always-on line.
     */
    private fun endHeldTrackNow(exit: AudioHandoffNative.DrainExit, outcome: HandoffEarlyEnd.Outcome, rearms: Int): SafeLine {
        val binder = held ?: endingTrack
        // A takeover released the track before this line was written: its first stop's result is the one that counts (L5), not a second stop.
        val accepted = binder?.let { HeldRecordControl.stop(it) } ?: firstStopAccepted
        if (binder != null) {
            AppLogger.i(T, "recording ended early: held track stop() accepted=$accepted (finishes the mic app-op)")
        }
        val startedAt = captureStartedAtMs
        val elapsedMs = if (startedAt > 0L) System.currentTimeMillis() - startedAt else 0L
        val line = HandoffEarlyEnd.timelineSafeLine(exit, outcome, rearms, MAX_REARMS, elapsedMs, accepted)
        AppLogger.e(T, line.render())
        runCatching { onEvent?.invoke(line) }
        return line
    }

    /** The track and ring a drain is leaving behind when no replacement follows (BabApps item 104). */
    internal class LeftoverTrack(track: IBinder?, val map: AutoCloseable?) {
        /** Cleared by [releaseLeftoverTrack] once the track is stopped, so this holder never keeps the proxy reachable while it is collected (G02-D2 fix). */
        @Volatile var track: IBinder? = track
            private set
        fun clearTrack() { track = null }
    }

    /** The leftover being ended right now by the drain thread, so [endHeldTrackNow] can still stop it after the refs were taken. */
    @Volatile private var endingTrack: IBinder? = null

    /**
     * Takes the references of the track the drain is leaving behind, under [stateLock] and only while [session] is still
     * the current recording (a call that began meanwhile keeps its own capture; null then). Taken BEFORE the call-end
     * settle wait, so a new call beginning during it cannot leave the old track uncollected (review L2); taking them
     * first also makes the later [releaseRefs] of [stop] find nothing left.
     */
    internal fun takeLeftoverTrack(session: Long): LeftoverTrack? = synchronized(stateLock) {
        if (session != sessionId) return@synchronized null
        LeftoverTrack(held, cblk).also { held = null; cblk = null }
    }

    /**
     * Stops, closes and collects what [takeLeftoverTrack] took: the same three steps the successful rebuild does for the
     * old track (stop finishes the mic app-op, close the cblk, collect the proxy). The outcome goes to the always-on
     * timeline (review L1): both field crashes (BabApps item 104) came under a second after the give-up.
     */
    internal fun releaseLeftoverTrack(
        left: LeftoverTrack?,
        collect: (IBinder) -> Unit = { forceReleaseCaptureInput(java.lang.ref.WeakReference(it)) },
    ): Boolean? {
        if (left == null) return null
        val outcome = LastTrackRelease.run(
            track = left.track,
            map = left.map,
            stop = { HeldRecordControl.stop(it) },
            closeMap = { it.close() },
            collect = collect,
        )
        left.clearTrack() // the holder must not keep the proxy alive from here on (the caller may hold `left` for a long time)
        // The collection runs on its own thread and logs whether the proxy really went; this line only says what was done here.
        val line = outcome.safeLine()
        AppLogger.i(T, line.render())
        runCatching { onEvent?.invoke(line) }
        return outcome.stopAccepted
    }

    /**
     * The terminal end of a drain while the call may still be up: take the leftover refs first, report the early end
     * (which may wait for the call-end verdict), and release the leftover whatever the verdict was.
     */
    private fun endCaptureAndRelease(exit: AudioHandoffNative.DrainExit, outcome: HandoffEarlyEnd.Outcome, rearms: Int, session: Long, cause: EndCause) {
        val hooks = takeoverHooks
        if (hooks != null && !TakeoverSwitch.isOn() && TakeoverClass.of(cause) == EndClass.SOURCE) runCatching { hooks.line(TakeoverLog.result(TakeoverResult.Skipped(SkipCode.SWITCHED_OFF))) } // off for 2.5.2: see TakeoverSwitch
        else if (hooks != null && TakeoverClass.of(cause) == EndClass.SOURCE && session == sessionId && takeoverTriedSession != session) {
            endWithTakeover(exit, outcome, rearms, session, cause, hooks)
            return
        }
        val left = takeLeftoverTrack(session); endingTrack = left?.track
        try {
            endForGoodUnlessCallOver(exit, outcome, rearms, session)
        } finally {
            endingTrack = null
            releaseLeftoverTrack(left)
        }
    }

    /**
     * A SOURCE end with the takeover available (G02-D2, design §3.2): release the leftover FIRST on every branch (so a refused, failed or
     * unproven takeover ends exactly as today), decide eligibility, run the continuation, and on anything but a stop fall back to today's tail.
     */
    private fun endWithTakeover(
        exit: AudioHandoffNative.DrainExit, outcome: HandoffEarlyEnd.Outcome, rearms: Int, session: Long, cause: EndCause, hooks: TakeoverHooks,
    ) {
        takeoverTriedSession = session // the cap: one attempt per call, whatever happens
        // Own frame: nothing of this drain thread may keep the proxy reachable once this returns (G02-D2 fix).
        val leftover = releaseLeftoverForTakeover(session)
        firstStopAccepted = leftover.stopAccepted
        // Explicit and finished BEFORE the ask: the recorder's proof reads the input list right after it is asked (G02-D2 fix, emulator 2026-12-03).
        collectLeftoverNow(leftover.proxy)
        val signal = TakeoverSignal().also { takeoverSignal = it }
        var result: TakeoverResult? = null
        try {
            if (isStoppingFor(session) || (stopFlag?.getInt(0) ?: 0) != 0) signal.set(TakeoverSignal.STOP)
            result = runTakeover(exit, session, cause, hooks, signal)
        } catch (e: Exception) {
            AppLogger.e(T, "the takeover failed unexpectedly: ${e.javaClass.simpleName}", e)
            runCatching { hooks.stopRecorder() }
        } finally {
            takeoverSignal = null
        }
        runCatching { hooks.line(TakeoverLog.result(result)) }
        // What the recorder did, as it kept it (closed words and small numbers), in the same always-on log.
        runCatching { TakeoverLog.recorderLines(hooks.recorderTrace()).forEach(hooks.line) }
        if (result is TakeoverResult.Stopped) {
            firstStopAccepted = null
            AppLogger.i(T, "takeover ended by the call ending: a normal end")
            return
        }
        try {
            endForGoodUnlessCallOver(exit, outcome, rearms, session)
        } finally {
            firstStopAccepted = null
        }
    }

    private class Leftover(val stopAccepted: Boolean?, val proxy: java.lang.ref.WeakReference<IBinder>?)

    /** Takes, stops and closes the leftover and returns only a WEAK reference to its proxy. No strong reference to it survives this call. */
    private fun releaseLeftoverForTakeover(session: Long): Leftover {
        val left = takeLeftoverTrack(session)
        synchronized(stateLock) { if (session == sessionId) pending = null } // a late delivery must not start a second capture into the output (C135)
        endingTrack = left?.track
        var weak: java.lang.ref.WeakReference<IBinder>? = null
        val accepted = releaseLeftoverTrack(left) { weak = java.lang.ref.WeakReference(it) }
        endingTrack = null
        return Leftover(accepted, weak)
    }

    /** Collects the app's proxy to the old track on THIS thread and logs the real outcome; the proof at the recorder then decides (never skipped on a failure). */
    private fun collectLeftoverNow(proxy: java.lang.ref.WeakReference<IBinder>?) {
        if (proxy == null) return
        if (ProxyCollector.collect(proxy)) AppLogger.i(T, "handoff proxy collected (whether the input is released is for the recorder's proof to say)")
        else AppLogger.w(T, "handoff capture input NOT released: the IAudioRecord proxy is still reachable after gc")
    }

    private fun runTakeover(exit: AudioHandoffNative.DrainExit, session: Long, cause: EndCause, hooks: TakeoverHooks, signal: TakeoverSignal): TakeoverResult {
        val sink = awaitSinkDrained(signal)
        val skip = TakeoverEligibility.decide(
            TakeoverEligibility.Inputs(
                endClass = TakeoverClass.of(cause), resilientAvailable = runCatching { hooks.resilientAvailable() }.getOrDefault(false), sessionCurrent = session == sessionId, stopping = signal.has(TakeoverSignal.STOP) || isStoppingFor(session),
                call = runCatching { hooks.callRead() }.getOrDefault(CallRead.UNKNOWN), sink = sink, shizukuHost = hooks.shizukuHost(),
                recorder = runCatching { hooks.recorder() }.getOrDefault(RecorderRead.DOWN), takeoverAlreadyTried = false,
                appCallRecording = hooks.appCallRecording(),
            ),
        )
        if (skip != null) return TakeoverResult.Skipped(skip)
        // This call's encoder, taken once: a relay that outlives its stop must never mark gaps into the NEXT call's encoder (r2 L2).
        val encoderOnce = encoderRef
        val part1 = encoderOnce?.shapeNow() ?: CaptureShape.UNKNOWN
        val reference = hooks.shapeReference(part1)
        runCatching { hooks.line(TakeoverLog.shapeReference(reference)) }
        val writeFd = recordingWriteFdNow
        val cancelHolder = arrayOfNulls<() -> Unit>(1)
        val composite = compositeSourceFor?.takeIf { it.first == session }?.second
        val ports = HandoffTakeoverPorts(
            hooks = hooks, askSourceText = composite, recordingWriteFd = writeFd, targetChannels = recordingChannels, targetRate = recordingRate,
            encoder = { encoderOnce }, reference = reference, audioEndNs = { lastDrainEndNs },
            register = { cancel ->
                synchronized(this) {
                    if (cancel != null) { cancelHolder[0] = cancel; activeRelayCancel = cancel }
                    else { if (activeRelayCancel === cancelHolder[0]) activeRelayCancel = null; cancelHolder[0] = null }
                }
            },
            tail = { ms -> addTail(session, ms) },
            part1Route = runCatching { hooks.part1Route() }.getOrNull(),
        )
        try {
            return TakeoverSegment(ports, signal).run()
        } finally {
            ports.noteEnd() // a gap whose both-sides check never passed is said at the end of the call ("the rest could not be checked")
        }
    }

    /** Polls FIONREAD on a duplicate of the encoder's read end, taken now and closed at once (never held: a held read end would hide a dead encoder's EPIPE). */
    private fun awaitSinkDrained(signal: TakeoverSignal): SinkRead {
        val deadline = System.nanoTime() + TakeoverThresholds.SINK_WAIT_MS * 1_000_000L
        while (true) {
            val read = readSinkBacklog()
            if (read != SinkRead.BUSY) return read
            if (System.nanoTime() >= deadline) return SinkRead.BUSY
            // A stop wakes the wait at once (r2 Kotlin LOW); eligibility then reads the stop and refuses as STOPPING.
            if (signal.await(TakeoverSignal.STOP, TakeoverThresholds.SINK_POLL_MS) != 0) return read
        }
    }

    private fun readSinkBacklog(): SinkRead {
        val enc = encodeThread
        if (enc == null || !enc.isAlive) return SinkRead.BUSY // a dead or missing encoder is not a sink that can take a new capture
        val end = sinkReadEnd ?: return SinkRead.UNKNOWN
        return runCatching {
            val dup = end.dup()
            try { if (ParcelFileDescriptor.AutoCloseInputStream(dup).available() == 0) SinkRead.DRAINED else SinkRead.BUSY } finally { runCatching { dup.close() } }
        }.getOrDefault(SinkRead.UNKNOWN)
    }

    internal fun setOnEventForTest(listener: ((SafeLine) -> Unit)?) { onEvent = listener }

    /** Test hooks for the takeover wiring (G02-D2): the real branch choice of [endCaptureAndRelease], and the recording pipe's read end. */
    internal fun endCaptureAndReleaseForTest(exit: AudioHandoffNative.DrainExit, outcome: HandoffEarlyEnd.Outcome, rearms: Int, session: Long, cause: EndCause) =
        endCaptureAndRelease(exit, outcome, rearms, session, cause)
    internal fun setSinkReadEndForTest(end: ParcelFileDescriptor?) { sinkReadEnd = end }
    internal fun resetTakeoverForTest() { TakeoverSwitch.forceForTest(null); takeoverTriedSession = -1L; takeoverHooks = null; takeoverSignal = null; sinkReadEnd = null; firstStopAccepted = null }

    private fun reportInvalidationRoute(segmentMs: Long) {
        val route = routeDescriber?.let { runCatching(it).getOrElse { SafeLine.of(L.HO_ROUTE_UNREADABLE) } } ?: SafeLine.of(L.HO_ROUTE_NOT_AVAILABLE)
        val line = SafeLine.of(L.HO_INVALIDATED, Arg.ms(segmentMs), Arg.line(route))
        AppLogger.w(T, line.render())
        runCatching { onEvent?.invoke(line) }
    }

    /**
     * The pause before a rebuild. Waits [HandoffEarlyEnd.REARM_BACKOFF_MS] in short steps and stops early on the stop flag;
     * false when a stop landed (nothing is rebuilt, the normal end follows).
     */
    private fun pauseBeforeRebuild(flag: ByteBuffer, session: Long, pauseMs: Long): Boolean {
        fun stopped() = flag.getInt(0) != 0 || isStoppingFor(session)
        var waited = 0L
        while (waited < pauseMs) {
            if (stopped()) return false
            try {
                Thread.sleep(REARM_BACKOFF_STEP_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return !stopped()
            }
            waited += REARM_BACKOFF_STEP_MS
        }
        return !stopped()
    }

    /** Test hook: [rebuild] for [session], returning whether a replacement capture was collected (it is closed again). */
    internal fun rebuildForTest(session: Long, ask: (() -> Boolean)?): Boolean =
        rebuild(session, ask)?.also { runCatching { it.cblk.close() } } != null

    /** Asks the daemon for a replacement capture and waits for it to be pushed back. */
    private fun rebuild(session: Long, ask: (() -> Boolean)?): Rearm? {
        rebuildCause = EndCause.REBUILD_REFUSED
        if (ask == null) {
            AppLogger.e(T, "no rebuild path wired for this session")
            return null
        }
        if (session != sessionId) {
            AppLogger.i(T, "not rebuilding: a new recording has begun since this one's capture ended")
            return null
        }
        // Anything parked now belongs to an attempt that has already been abandoned. Collecting it
        // would point the drain at shared memory whose track is gone, so it is closed before asking.
        rearmed.clear()
        rearmSession = session
        awaitingRearm = true
        return try {
            val asked = runCatching { ask() }
            if (asked.isFailure) {
                val why = asked.exceptionOrNull()
                rebuildCause = EndCause.REBUILD_THREW
                AppLogger.e(T, "rebuild request threw: ${asked.exceptionOrNull()?.message}")
                runCatching { onEvent?.invoke(SafeLine.of(L.HO_REARM_FAILED, why?.let { Arg.cls(it) } ?: Arg.line(SafeLine.of(M.MICDIAG_PS_NONE)))) }
                return null
            }
            // False now also means the app REJECTED the re-armed delivery: the recorder reads G06-B's accepted flag, so a
            // rejection is never reported as accepted (sweep M5). Either way: the existing failure path, said always-on.
            if (asked.getOrNull() != true) {
                AppLogger.e(T, "the daemon refused to re-arm the capture, or the app rejected the replacement")
                runCatching { onEvent?.invoke(SafeLine.of(L.HO_REARM_REFUSED)) }
                return null
            }
            // Usually already parked by the time we get here, so this returns at once. The timeout
            // only covers a daemon that answered the request but delivers late.
            rearmed.takeWithin(REARM_WAIT_MS)
                ?: run {
                    rebuildCause = EndCause.REBUILD_LATE
                    AppLogger.e(T, "no re-armed capture arrived within ${REARM_WAIT_MS}ms")
                    runCatching { onEvent?.invoke(SafeLine.of(L.HO_REARM_LATE, Arg.ms(REARM_WAIT_MS.toLong()))) }
                    null
                }
        } finally {
            // Cleared BEFORE the flag, deliberately. A delivery landing in this window while the flag
            // is still set merely parks and is closed by the next attempt's clear(); one landing after
            // the flag is cleared would fall through to the ordinary path and could start a second
            // capture against the same output. A stranded fd is the cheaper of the two failures.
            // Only if this session still owns the flag: a new call's own rebuild may have set it since.
            if (rearmSession == session) {
                rearmed.clear()
                awaitingRearm = false
            }
        }
    }

    /**
     * Did the file get the whole call?
     *
     * One check that catches a short recording **whatever caused it** — an invalidated track, a dead
     * encoder, a stalled ring, a cause nobody has thought of yet. Everything else in this class
     * reports a specific known failure; this reports the symptom, so a new failure mode cannot be
     * silent the way the 2026-09-04 one was (a 710-second call, 1.06 seconds recorded, nothing said).
     *
     * Compares audio actually encoded against how long the capture was up. A little slack is normal —
     * codec priming, the final partial frame, the moments either side of the drain — so only a real
     * shortfall is reported, and it is reported at ERROR with both numbers.
     */
    private fun reportCompleteness() {
        val startedAt = captureStartedAtMs
        if (startedAt <= 0L) return
        val wallSeconds = (System.currentTimeMillis() - startedAt) / 1000f
        val encodedSeconds = encoderRef?.encodedSeconds ?: 0f
        captureStartedAtMs = 0L
        encoderRef = null
        if (wallSeconds < MIN_CHECKABLE_SECONDS) return

        val ratio = encodedSeconds / wallSeconds
        if (ratio >= COMPLETE_ENOUGH) {
            AppLogger.i(T, "recording complete: ${"%.1f".format(encodedSeconds)}s encoded of ${"%.1f".format(wallSeconds)}s captured")
        } else {
            AppLogger.e(
                T,
                "RECORDING IS SHORT: only ${"%.1f".format(encodedSeconds)}s of audio for a " +
                    "${"%.1f".format(wallSeconds)}s capture (${(ratio * 100).toInt()}%). The rest of " +
                    "the call is NOT in the file — see the drain/encode lines above for why."
            )
        }
    }
}
