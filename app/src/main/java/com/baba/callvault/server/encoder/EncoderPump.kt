/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.encoder

/**
 * The one feed-and-drain loop for every CallVault encoder (BabApps #432, #205), used by the direct, handoff and VoIP paths.
 *
 * Each loop here has a deadline, so a codec that stops freeing input buffers or never emits end of stream cannot hold its
 * thread forever (the old drains looped on INFO_TRY_AGAIN_LATER until an EOS that could never come):
 *  - [feed]: an input buffer is waited for at most [FEED_WEDGE_MS] (draining output between tries); past it the pump is
 *    WEDGED and later chunks are dropped at once and counted, never waited for again;
 *  - [finish]: the EOS buffer is queued with retries for at most [EOS_QUEUE_MS], then the drain to EOS runs at most
 *    [EOS_DRAIN_MS]; then the codec and the muxer are stopped and released on the CALLING thread (the encoder's own).
 *
 * What did not happen is said, never hidden: [End.eosReached] false (the tail may be missing), [End.muxStopOk] false (the
 * trailer was not written, which used to be swallowed by a runCatching while the file was still called finalised).
 * Not thread-safe: one encoder thread drives it.
 */
class EncoderPump(private val io: EncoderIo, private val now: () -> Long = { System.nanoTime() / 1_000_000L }) {

    enum class Feed { QUEUED, RECOVERED, DROPPED, WEDGED }

    /** How the encoder ended. [confirmed] only when the tail reached EOS and the trailer was written. */
    data class End(val eosReached: Boolean, val muxStopOk: Boolean, val wedged: Boolean) {
        /** The recorder's finish-line state: the encoder is done either way; FAILED when the trailer could not be written. */
        val state: FinishLine.State get() = if (muxStopOk) FinishLine.State.FINALISED else FinishLine.State.FAILED
        val confirmed: Boolean get() = eosReached && muxStopOk
    }

    private var muxerStarted = false
    private var eosSeen = false

    @Volatile var droppedChunks: Long = 0L
        private set
    @Volatile var recoveredChunks: Long = 0L
        private set

    /** True once one chunk waited [FEED_WEDGE_MS] for an input buffer in vain. */
    @Volatile var isWedged: Boolean = false
        private set

    /**
     * Queues [length] bytes of [data]. Retries a busy codec (draining between tries) until [maxAttempts] retries are spent
     * (DROPPED: this chunk only) or [FEED_WEDGE_MS] has passed (WEDGED: this and every later chunk).
     */
    fun feed(data: ByteArray, length: Int, ptsUs: Long, maxAttempts: Int = Int.MAX_VALUE): Feed {
        if (isWedged) { droppedChunks++; return Feed.WEDGED }
        val deadline = now() + FEED_WEDGE_MS
        var index = io.dequeueInput(DEQUEUE_TIMEOUT_US)
        var attempts = 0
        while (index < 0) {
            if (now() >= deadline) { isWedged = true; droppedChunks++; return Feed.WEDGED }
            if (attempts >= maxAttempts) { droppedChunks++; return Feed.DROPPED }
            attempts++
            drain()
            index = io.dequeueInput(DEQUEUE_TIMEOUT_US)
        }
        io.queueInput(index, data, length, ptsUs)
        if (attempts > 0) recoveredChunks++
        drain()
        return if (attempts > 0) Feed.RECOVERED else Feed.QUEUED
    }

    /** Moves whatever output is ready into the muxer without waiting. Bounded by [DRAIN_STEP_MS]. */
    fun drain() {
        val deadline = now() + DRAIN_STEP_MS
        while (now() < deadline) {
            if (!step(0L)) return
        }
    }

    /** One output dequeue; false when there is nothing more to take now (or EOS was seen). */
    private fun step(timeoutUs: Long): Boolean = when (val ev = io.dequeueOutput(timeoutUs)) {
        OutputEvent.FormatChanged -> {
            if (!muxerStarted) { io.startMuxer(); muxerStarted = true }
            true
        }
        OutputEvent.TryAgain -> false
        OutputEvent.Other -> true
        is OutputEvent.Buffer -> {
            io.writeAndRelease(ev.index, ev.size, ev.config, muxerStarted)
            if (ev.eos) { eosSeen = true; false } else true
        }
    }

    /**
     * Queues EOS (bounded), drains to it (bounded), then stops and releases the codec and the muxer, in that order, on this
     * thread. Never throws; what failed is in the result.
     */
    fun finish(): End {
        val eosQueued = runCatching { queueEos() }.getOrDefault(false)
        if (eosQueued) runCatching { drainToEos() } else runCatching { drain() }
        runCatching { io.stopCodec() }
        runCatching { io.releaseCodec() }
        // Muxer last among writers: stop() writes the trailer (without it an MP4 does not play). A muxer that never started
        // has no trailer to write, which is not a finished file either.
        val muxStopOk = muxerStarted && runCatching { io.stopMuxer() }.isSuccess
        runCatching { io.releaseMuxer() }
        return End(eosReached = eosSeen, muxStopOk = muxStopOk, wedged = isWedged)
    }

    private fun queueEos(): Boolean {
        val deadline = now() + EOS_QUEUE_MS
        var index = io.dequeueInput(DEQUEUE_TIMEOUT_US)
        while (index < 0) {
            if (now() >= deadline) return false
            drain()
            index = io.dequeueInput(DEQUEUE_TIMEOUT_US)
        }
        io.queueEos(index)
        return true
    }

    private fun drainToEos() {
        val deadline = now() + EOS_DRAIN_MS
        while (!eosSeen && now() < deadline) {
            step(EOS_DEQUEUE_TIMEOUT_US)
        }
    }

    companion object {
        /** One chunk waits at most this long for an input buffer before the codec is called wedged. */
        const val FEED_WEDGE_MS = 2_000L

        /** The EOS buffer is retried at most this long. */
        const val EOS_QUEUE_MS = 1_000L

        /** The drain to EOS runs at most this long ([StopBudget.EOS_DRAIN_MS]). */
        const val EOS_DRAIN_MS = StopBudget.EOS_DRAIN_MS

        /**
         * The worst case of [finish] in its bounded steps (📐 from the constants): EOS queue 1 s (+ one 1 s drain step) and the
         * EOS drain 3 s. The framework calls after it (codec stop/release, muxer stop/release) have no deadline of their own: a
         * wedged codec there cannot be cancelled from Java, and the caller's wait (the app's late bound) is the real deadline.
         */
        const val FINISH_WORST_MS = EOS_QUEUE_MS + 1_000L + StopBudget.EOS_DRAIN_MS

        /** A non-waiting drain gives up after this long even if the codec keeps producing (it never should). */
        private const val DRAIN_STEP_MS = 1_000L

        private const val DEQUEUE_TIMEOUT_US = 10_000L
        private const val EOS_DEQUEUE_TIMEOUT_US = 100_000L
    }
}
