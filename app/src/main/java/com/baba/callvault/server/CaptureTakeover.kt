/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.ParcelFileDescriptor
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/** The audio mode the takeover reads (step 6): a call is up only in these two. */
internal enum class ModeRead { IN_CALL, IN_COMMUNICATION, NOT_A_CALL, UNKNOWN }

/** The result of the release proof (design §3.6). */
internal sealed class ProofResult {
    object Proven : ProofResult()
    class Unproven(val why: ProofCode) : ProofResult()
}

/** What the takeover opened: a started record, in the shape the HAL gave. */
internal class OpenedCapture(val record: TakeoverRecord, val channels: Int, val rate: Int, val composite: CallComposite? = null) {
    /** Closes what a composite capture opened beside the record (the sink); the record itself is released by whoever owns it. Never throws. */
    fun disposeComposite() { runCatching { composite?.closeCandidate() } }
}

/** Why an open failed, so the answer says which (the record, if any, was already released by the opener). */
internal enum class OpenFailure { OPEN_FAILED, START_FAILED }

/** The result of an open: a capture, or the reason there is none. */
internal class OpenResult(val capture: OpenedCapture?, val failure: OpenFailure?)

/**
 * Everything a takeover needs from the recorder and the platform, so the gate and lock logic is tested without a phone.
 * Every call here is bounded or local; the one that is not (the open) is covered by the app's 4 s and a late result is
 * disposed at install (design §3.3 step 7).
 */
internal interface TakeoverDeps {
    /** The recorder's recording latch: a capture of any other kind is running. */
    fun isRecording(): Boolean

    /** An app-call (VoIP) session is armed or running in the recorder. */
    fun hasVoipSession(): Boolean

    /** Releases the delivered handoff record (an atomic take-once; idempotent). */
    fun releaseHeld()

    /**
     * The takeover's own release, before the proof only: releases like [releaseHeld] and ALSO finishes collecting the recorder's proxy on this
     * thread, so the proof does not race it. Never used by [CaptureTakeover.stop] or destroy, which must not wait for a collection.
     */
    fun releaseHeldForProof()

    /** Waits until the old input is gone from audio policy and AudioFlinger, or says why not. Stops at once on [shouldStop]. */
    fun prove(sessions: Set<Int>, shouldStop: () -> Boolean): ProofResult

    /** The audio mode, bounded (300 ms). */
    fun readMode(): ModeRead

    /** Opens and starts a VOICE_CALL record: stereo first when [channels] is 2, then mono. May throw; never installs. */
    fun open(source: String, rate: Int, channels: Int): OpenResult
}

/** The place a takeover's record goes and the threads that stream it (the feed, design §3.3 step 8-9). */
internal interface TakeoverFeedPort {
    /** Makes [record] current when [allowed] says so (under the slot's own µs lock); otherwise disposes it on the caller's thread. */
    fun install(record: TakeoverRecord, allowed: () -> Boolean): Boolean

    /** Starts the reader and writer threads for the installed record and writes FIRST before any PCM. */
    fun start(capture: OpenedCapture, pcmOut: ParcelFileDescriptor, ctlOut: ParcelFileDescriptor)

    /** Takes the record, releases it, flushes, writes END(STOP) and closes both write ends. Never waits for a lock. */
    fun stop()
}

/** Bounds of the takeover, all in one place (design §3.3, §3.7-B). */
internal object TakeoverTiming {
    /** How long a takeover waits for the takeover lock before it refuses with BUSY (r6 N1), and the stray release likewise. */
    const val LOCK_WAIT_MS = 2_000L
    const val STRAY_LOCK_WAIT_MS = 500L

    /**
     * How long the open (a record built and started in audioserver) may take (r2 M1). Normal is tens of milliseconds. Plus the proof (1.5 s) and the
     * mode read (0.3 s) it stays under the app's 4 s, so a wedged audioserver is answered by us (OPEN_TIMEOUT) before the app gives up (UNKNOWN).
     */
    const val OPEN_BOUND_MS = 2_000L
}

/**
 * The recorder side of #400 (design W5-G02-D2 r3.1 §3.3): after the app's handoff capture ended while the call is still up, release
 * the old input, prove it released, open a new VOICE_CALL capture and stream it into the app's two pipes.
 *
 * The rules this class keeps:
 *  1. `captureGate` is held only for a precondition CAS (µs). The long part runs under [lock] (M1), which `stopHandoff` never takes.
 *  2. [lock] is waited for with `tryLock`, never `lock()` (N1): a takeover that cannot get it in [lockWaitMs] answers BUSY and did
 *     nothing, so no recorder thread ever waits on a dead call.
 *  3. Before each step and at install the takeover checks `handoffOpen` and its generation (R5-M1). A stale open is disposed by
 *     the thread that made it.
 *  4. [TakeoverState.takeoverBusy] is cleared only here, in `finally`, after anything not installed was disposed (L4); for a
 *     TAKEN takeover the feed clears it when its slot is emptied.
 *  5. Both PFDs we were given are closed on every answer except TAKEN, where the feed owns them.
 */
internal class CaptureTakeover(
    private val state: TakeoverState,
    private val captureGate: Any,
    private val deps: TakeoverDeps,
    private val feed: TakeoverFeedPort,
    private val trace: TakeoverTrace,
    private val lockWaitMs: Long = TakeoverTiming.LOCK_WAIT_MS,
    private val openBoundMs: Long = TakeoverTiming.OPEN_BOUND_MS,
) {
    /** Owned by takeovers. The stray release is the only other user; `stopHandoff` never takes it (M1). */
    val lock = ReentrantLock()

    fun takeOver(
        pcmOut: ParcelFileDescriptor?,
        ctlOut: ParcelFileDescriptor?,
        source: String?,
        sampleRate: Int,
        channels: Int,
        callToken: Long,
    ): TakeoverReply {
        // A COMPOSITE source without the user's channel or the carrier set is refused before anything is released: a sink on a guessed side would overwrite the user.
        val badComposite = CompositeSource.isComposite(source) && CompositeSource.parse(source) == null
        if (pcmOut == null || ctlOut == null || source == null || sampleRate <= 0 || channels !in 1..2 || badComposite) {
            closeBoth(pcmOut, ctlOut)
            return refuse(TakeoverCode.REFUSED_BAD_ARGS)
        }
        // Step 1: a CAS under the gate and nothing else (µs).
        var myGen = 0L
        val pre = synchronized(captureGate) {
            when {
                callToken == 0L -> TakeoverCode.REFUSED_NO_TOKEN
                !state.handoffOpen.get() -> TakeoverCode.REFUSED_NOT_OPEN
                state.isStaleToken(callToken) -> TakeoverCode.REFUSED_STALE_CALL
                state.takenOverToken.get() == callToken -> TakeoverCode.REFUSED_ALREADY
                deps.isRecording() || deps.hasVoipSession() -> TakeoverCode.REFUSED_OTHER_CAPTURE
                !state.takeoverBusy.compareAndSet(false, true) -> TakeoverCode.REFUSED_OTHER_CAPTURE
                else -> {
                    state.takenOverToken.set(callToken)
                    myGen = state.handoffGen.get()
                    null
                }
            }
        }
        if (pre != null) {
            trace.note(TakeoverTrace.Event.PRECOND, pre)
            closeBoth(pcmOut, ctlOut)
            return refuse(pre)
        }
        // From here takeoverBusy is ours: the finally below clears it, whatever happens.
        var installed = false
        var streaming = false // the feed owns both pipes and the busy flag once it started
        var locked = false
        var composedOpen: OpenedCapture? = null
        try {
            locked = lock.tryLock(lockWaitMs, TimeUnit.MILLISECONDS)
            if (!locked) {
                // Nothing was done, so the call's one try is not spent: a retry may ask again (r2 Kotlin LOW).
                state.takenOverToken.compareAndSet(callToken, 0L)
                trace.note(TakeoverTrace.Event.PRECOND, TakeoverCode.REFUSED_BUSY)
                return refuse(TakeoverCode.REFUSED_BUSY)
            }
            fun stale() = !state.handoffOpen.get() || state.handoffGen.get() != myGen
            if (stale()) return refuse(TakeoverCode.REFUSED_STOPPED)

            deps.releaseHeldForProof()
            if (stale()) return refuse(TakeoverCode.REFUSED_STOPPED)

            when (val proof = deps.prove(state.sessionsSnapshot(), ::stale)) {
                is ProofResult.Unproven -> {
                    trace.note(TakeoverTrace.Event.PROOF, proof.why)
                    return if (stale()) refuse(TakeoverCode.REFUSED_STOPPED) else refuse(TakeoverCode.RELEASE_UNPROVEN, proof.why)
                }
                ProofResult.Proven -> trace.note(TakeoverTrace.Event.PROOF)
            }
            if (stale()) return refuse(TakeoverCode.REFUSED_STOPPED)

            when (deps.readMode()) {
                ModeRead.IN_CALL, ModeRead.IN_COMMUNICATION -> {}
                ModeRead.NOT_A_CALL -> { trace.note(TakeoverTrace.Event.MODE, TakeoverCode.REFUSED_NO_CALL); return refuse(TakeoverCode.REFUSED_NO_CALL) }
                ModeRead.UNKNOWN -> { trace.note(TakeoverTrace.Event.MODE, TakeoverCode.REFUSED_MODE_UNKNOWN); return refuse(TakeoverCode.REFUSED_MODE_UNKNOWN) }
            }
            if (stale()) return refuse(TakeoverCode.REFUSED_STOPPED)

            val opened = boundedOpen(source, sampleRate, channels)
            if (opened == null) {
                trace.note(TakeoverTrace.Event.OPEN, TakeoverCode.OPEN_TIMEOUT)
                return refuse(TakeoverCode.OPEN_TIMEOUT)
            }
            val capture = opened.capture
            composedOpen = capture
            if (capture == null) {
                trace.note(TakeoverTrace.Event.OPEN, opened.failure ?: OpenFailure.OPEN_FAILED)
                return refuse(if (opened.failure == OpenFailure.START_FAILED) TakeoverCode.START_FAILED else TakeoverCode.OPEN_FAILED)
            }
            // Step 8: install under the slot's own lock. A refused install is disposed on THIS thread, the one that opened it.
            val accepted = feed.install(capture.record) { state.handoffOpen.get() && state.handoffGen.get() == myGen }
            if (!accepted) {
                // stopHandoff itself grows the generation, so "same generation" can never be seen after a stop. What tells a plain stop
                // from a NEW call (R5-M1) is whether a handoff is open again: open + another generation = this open came late.
                capture.disposeComposite()
                val newCallBegan = state.handoffOpen.get()
                if (newCallBegan) trace.note(TakeoverTrace.Event.LATE_OPEN_DISPOSED)
                return refuse(if (newCallBegan) TakeoverCode.REFUSED_LATE_OPEN else TakeoverCode.REFUSED_STOPPED)
            }
            installed = true
            trace.note(TakeoverTrace.Event.OPEN, null, capture.channels.toLong(), capture.rate.toLong())
            feed.start(capture, pcmOut, ctlOut)
            streaming = true
            return TakeoverReply(TakeoverCode.TAKEN, capture.rate, capture.channels)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return refuse(TakeoverCode.ERROR)
        } catch (e: Throwable) {
            // Throwable on purpose (r2 Kotlin LOW): an Error (an OOM from Thread.start, say) must still release the record, clear busy, close the pipes and be
            // answered, or the recorder stays "busy" for good and the mic stays held. This is the one boundary where the answer has to get back.
            trace.note(TakeoverTrace.Event.OPEN, TakeoverCode.ERROR)
            // A record installed but not started is the feed's to take: one stop releases it (take-once).
            if (installed && !streaming) {
                runCatching { feed.stop() }
                onFeedEnded()
            }
            // A composite opened beside the record but never handed to the feed: its sink goes with it.
            if (!streaming) runCatching { composedOpen?.disposeComposite() }
            return refuse(TakeoverCode.ERROR)
        } finally {
            if (locked) lock.unlock()
            // Anything that was not handed to the feed is closed here; a TAKEN takeover's ends belong to the feed now.
            if (!streaming) closeBoth(pcmOut, ctlOut)
            // L4: cleared after the dispose above, never by a stop. A TAKEN takeover's flag is cleared by [onFeedEnded].
            if (!streaming) state.takeoverBusy.set(false)
        }
    }

    /**
     * The open, on its own bounded thread (r2 M1): a hung audioserver call never holds this binder thread, the lock or `takeoverBusy`. After the bound
     * the takeover answers OPEN_TIMEOUT; a record that comes back late is disposed by the thread that opened it (never installed). The cell decides who
     * owns the result: whoever sets it first (the worker delivering, or the caller giving up).
     */
    private fun boundedOpen(source: String, rate: Int, channels: Int): OpenResult? {
        val cell = AtomicReference<Any?>(null)
        val gaveUp = Any()
        val answer = BoundedCall.run(BoundedName.TAKEOVER_OPEN, openBoundMs) {
            val result = deps.open(source, rate, channels)
            if (!cell.compareAndSet(null, result)) disposeLate(result)
            result
        }
        return when (answer) {
            is BoundedResult.Done -> answer.value
            is BoundedResult.Threw -> throw answer.error
            // TimedOut, Busy (an earlier hung open still runs: none was started) or no value: give up, unless the result arrived in the same instant.
            else -> if (cell.compareAndSet(null, gaveUp)) null else cell.get() as? OpenResult
        }
    }

    private fun disposeLate(result: OpenResult) {
        result.capture?.disposeComposite()
        val record = result.capture?.record ?: return
        RecordRelease.run({ record.stop() }, { record.release() })
        trace.note(TakeoverTrace.Event.LATE_OPEN_DISPOSED)
    }

    /**
     * The first delivery of a call (`startHandoff`, under the capture gate): opens the takeover state AND forgets the last call's trace lines (r2 M4), so
     * what the app reads back at the end is this call's. A re-arm changes neither.
     */
    fun onFirstDelivery(): Boolean {
        val first = state.onDelivery()
        if (first) trace.clear()
        return first
    }

    /**
     * The stop path (`stopHandoff`, the stray release's handoff step, `destroy`), design §3.3: never waits. It closes the handoff with
     * a CAS, then takes the feed's record through the slot (µs). It does not take [lock] and does not clear `takeoverBusy` (L4).
     */
    fun stop() {
        state.onStop()
        runCatching { feed.stop() }
        runCatching { deps.releaseHeld() }
    }

    /** The feed calls this once its slot is emptied (the record released), so the recorder reads as free again. */
    fun onFeedEnded() {
        state.takeoverBusy.set(false)
    }

    private fun refuse(code: TakeoverCode, why: ProofCode? = null) = TakeoverReply.refused(code, why)

    private fun closeBoth(a: ParcelFileDescriptor?, b: ParcelFileDescriptor?) {
        runCatching { a?.close() }
        runCatching { b?.close() }
    }
}

/** The one place a start path claims the recorder's recording latch, so a running takeover refuses it too (M5). */
internal object RecordingLatch {
    /** True when the caller won the latch. Under [captureGate], as every claim is. */
    fun claim(captureGate: Any, recordingActive: java.util.concurrent.atomic.AtomicBoolean, state: TakeoverState): Boolean =
        synchronized(captureGate) { !state.isBusy() && recordingActive.compareAndSet(false, true) }
}
