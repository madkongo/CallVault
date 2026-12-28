/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The hand-off between the thread that empties the `AudioRecord` ring and the thread that encodes —
 * issue #28b.
 *
 * **Why it exists.** Reading, downmixing, encoding, and writing to the file used to run on one thread,
 * so any stall anywhere in that chain stopped the ring being emptied, and the ring holds only ~80 ms.
 * Whatever overflows is discarded silently. The native handoff path solved this years ago by copying
 * frames out of the ring and advancing immediately (`audiohandoff.cpp`, *"DECOUPLE ring consumption
 * from downstream"*); this is the same move in Kotlin for the direct path.
 *
 * **The one rule: [offer] never waits.** Anything the reader waits for is time the ring is filling. A
 * full queue therefore drops the chunk and says so, rather than blocking — the loss is the same either
 * way, but this way it is counted rather than silent. The queue is sized so that only a stall far longer
 * than any encoder hiccup can fill it.
 *
 * Buffers are pooled because this runs 47 times a second for the length of a call, and the alternative
 * is a garbage-collection pause inside the capture loop — the very thing being defended against.
 *
 * **Gaps (BabApps #571), opt in with [carryGaps].** Audio that never reached the encoder must come out of it as silence of the same length,
 * or the file drifts from the call's clock. With [carryGaps] on, a chunk [offer] drops adds its frames to a pending count, [addGap] adds the
 * frames of a span the reader knows was lost (a dead record, the composite's gaps), and the next chunk that does get in carries the pending
 * count as [Chunk.gapBefore]. A gap added while nothing is pending is an entry of its own (length 0), so the silence of a long dead span can
 * be written as it accrues. What is still pending at [close] is [tailGap]. With [carryGaps] off (the takeover feed) nothing here changes.
 */
class CaptureChunkQueue(
    private val chunkBytes: Int,
    capacityChunks: Int,
    private val carryGaps: Boolean = false,
    /** Bytes per frame of the PCM offered, to count a dropped chunk in frames. */
    private val frameBytes: Int = 4,
) {

    /** Why frames were lost; counted separately for the call's `direct gaps` line. */
    enum class GapKind { DEAD, COMPOSITE, DROP }

    /**
     * One PCM chunk. [bytes] is pooled and valid only until it is handed back with [recycle]. [gapBefore] is the number of frames lost
     * right before it (always 0 unless [carryGaps]); a gap-only entry has [length] 0.
     */
    class Chunk(
        val bytes: ByteArray,
        val length: Int,
        val gapBefore: Long = 0L,
        val ticket: GapTicket? = null,
        /** Frames of call time that are NOT in the file, marked before this entry's audio (GAP windows only; BabApps #569 r7, design D17). */
        val splice: Long = 0L,
    )

    /**
     * A gap whose size is not known yet (BabApps #569 r4, design §5.2): the reader queues it when audio returns on the same record and decides
     * it from a fresh mode read a moment later. Exactly one of the reader's [tryResolve] and the encoder's [tryAbandon] wins (a CAS on [state]);
     * the reader writes [frames] BEFORE its CAS and the encoder reads it only after seeing RESOLVED.
     */
    class GapTicket(val lostMs: Long, val padFrames: Long) {
        private val state = java.util.concurrent.atomic.AtomicInteger(PENDING)
        private val done = java.util.concurrent.CountDownLatch(1)
        @Volatile private var framesValue = 0L
        @Volatile private var markedValue = 0L

        /** The frames the reader resolved it to; only meaningful once [isResolved]. */
        val frames: Long get() = framesValue

        /** Call time not in the file that the encoder marks as GAP windows at this ticket's place (design D3); only meaningful once [isResolved]. */
        val markedFrames: Long get() = markedValue
        val isResolved: Boolean get() = state.get() == RESOLVED
        val isPending: Boolean get() = state.get() == PENDING

        /** True when this call decided the ticket (the reader's side): [frames] of silence to write, [marked] frames to mark only. */
        fun tryResolve(frames: Long, marked: Long = 0L): Boolean {
            framesValue = frames.coerceAtLeast(0L)
            markedValue = marked.coerceAtLeast(0L)
            if (!state.compareAndSet(PENDING, RESOLVED)) return false
            done.countDown()
            return true
        }

        /** True when this call decided the ticket as nothing (the encoder's side, when it could wait no longer). */
        fun tryAbandon(): Boolean {
            if (!state.compareAndSet(PENDING, ABANDONED)) return false
            done.countDown()
            return true
        }

        /** Waits up to [ms] for either side to decide; true when decided. */
        fun await(ms: Long): Boolean = done.await(ms, TimeUnit.MILLISECONDS)

        private companion object {
            const val PENDING = 0
            const val RESOLVED = 1
            const val ABANDONED = 2
        }
    }

    private val ready = ArrayBlockingQueue<Chunk>(capacityChunks + 1) // +1 so [close] can always signal
    private val pool = ArrayBlockingQueue<ByteArray>(capacityChunks + 1)
    private val capacity = capacityChunks
    private val poison = Chunk(ByteArray(0), -1)

    @Volatile private var closed = false

    private val gapLock = Any()
    private var pendingGap = 0L // guarded by gapLock
    private val gapTotals = LongArray(GapKind.entries.size) // guarded by gapLock
    private var pendingSplice = 0L // guarded by gapLock
    private var refusedChunks = 0L
    private var refusedFrames = 0L
    private var tailRead = false
    private var lateSplices = 0L

    /** The last splice the encoder can still apply. Later splices belong in the late reader report. */
    internal fun encoderTailSplice(): Long = synchronized(gapLock) {
        tailRead = true
        tailSplice
    }

    internal fun refusedLine(): String? = synchronized(gapLock) {
        if (!closed) return null
        val rate = DirectCaptureConfig.SAMPLE_RATE
        "direct capture stop: refused chunks=$refusedChunks ms=${refusedFrames * 1000 / rate} splicesMs=${lateSplices * 1000 / rate} after close"
    }

    /** Test seam (design T53): runs inside [offer]'s locked section, after the closed check. Null in production. */
    @Volatile internal var offerHookForTest: (() -> Unit)? = null

    /** Chunks the reader had to throw away because the encoder was too far behind. */
    @Volatile var droppedChunks: Long = 0L
        private set

    /** The deepest the queue ever got — how close a call ran to the edge, for a bug report. */
    @Volatile var peakDepth: Int = 0
        private set

    /** Frames still pending when the queue closed (0 before that, and always 0 without [carryGaps]). */
    @Volatile var tailGap: Long = 0L
        private set

    /** Splice frames that arrived after [close] or were still pending at it: marked by the encoder after the drain (design D17). */
    @Volatile var tailSplice: Long = 0L
        private set

    /** True once [close] ran. */
    val isClosed: Boolean get() = closed

    /** Chunks waiting to be encoded right now. */
    val depth: Int get() = ready.count { it !== poison }

    /** Frames lost for [kind] so far (counted when added, whether or not they have left the queue yet). */
    fun gapFrames(kind: GapKind): Long = synchronized(gapLock) { gapTotals[kind.ordinal] }

    /**
     * Copies [len] bytes of [src] into the queue. Returns false when the chunk was dropped — either the
     * encoder is too far behind, or the queue is closed. NEVER blocks. Call from the reader thread only.
     */
    // The closed check and the enqueue share the lock [close] takes, so no chunk can land behind the poison (design D11).
    fun offer(src: ByteArray, len: Int): Boolean = synchronized(gapLock) { offerLocked(src, len) }

    private fun offerLocked(src: ByteArray, len: Int): Boolean {
        if (closed) {
            refusedChunks++
            refusedFrames += len / frameBytes
            return false
        }
        offerHookForTest?.invoke()
        if (depth >= capacity) {
            droppedChunks++
            noteDropped(len)
            return false
        }
        val buf = pool.poll() ?: ByteArray(chunkBytes)
        System.arraycopy(src, 0, buf, 0, len)
        val carried = takePending()
        val splice = pendingSplice
        if (!ready.offer(Chunk(buf, len, carried, splice = splice))) {
            pool.offer(buf)
            returnPending(carried)
            droppedChunks++
            noteDropped(len)
            return false
        }
        pendingSplice = 0L
        val d = depth
        if (d > peakDepth) peakDepth = d
        return true
    }

    /**
     * [frames] frames of call time that are not in the file (BabApps #569 r7, design D17): the encoder marks them as GAP windows at this place in
     * the stream and writes nothing. An entry of its own when nothing is pending and there is room; otherwise it rides on the next entry; on a
     * closed queue it joins [tailSplice]. NEVER blocks and never drops. Needs [carryGaps].
     */
    fun addSplice(frames: Long) {
        if (!carryGaps || frames <= 0L) return
        synchronized(gapLock) {
            when {
                closed -> {
                    tailSplice += frames
                    if (tailRead) lateSplices += frames
                }
                pendingGap == 0L && pendingSplice == 0L && depth < capacity && ready.offer(Chunk(NO_BYTES, 0, 0L, splice = frames)) -> {}
                else -> pendingSplice += frames
            }
        }
    }

    /**
     * [frames] frames of audio the reader knows never reached the queue (a dead record, a span of the composite). Needs [carryGaps]; a gap
     * added with nothing pending and room in the queue is an entry of its own, otherwise it joins what is pending. NEVER blocks and never
     * loses frames. Call from the reader thread only.
     */
    fun addGap(frames: Long, kind: GapKind) {
        if (!carryGaps || frames <= 0L) return
        synchronized(gapLock) {
            gapTotals[kind.ordinal] += frames
            when {
                closed -> tailGap += frames
                pendingGap == 0L && depth < capacity && ready.offer(Chunk(NO_BYTES, 0, frames, splice = pendingSplice)) -> pendingSplice = 0L
                else -> pendingGap += frames
            }
        }
    }

    /**
     * Queues an undecided gap behind everything already queued; the encoder waits for it when it reaches it. Null (nothing queued) when the queue
     * carries no gaps, is closed or is full: the caller then decides at once. NEVER blocks. Call from the reader thread only.
     */
    fun addPendingGap(lostMs: Long, padFrames: Long): GapTicket? {
        if (!carryGaps) return null
        val ticket = GapTicket(lostMs, padFrames)
        synchronized(gapLock) {
            if (closed || depth >= capacity) return null
            if (!ready.offer(Chunk(NO_BYTES, 0, pendingGap, ticket, splice = pendingSplice))) return null
            pendingGap = 0L
            pendingSplice = 0L
        }
        return ticket
    }

    /** The reader decided [ticket] to [frames] (counted in the dead total when it won); false when the encoder abandoned it first. */
    fun resolveTicket(ticket: GapTicket, frames: Long, kind: GapKind = GapKind.DEAD, marked: Long = 0L): Boolean {
        if (!ticket.tryResolve(frames, marked)) return false
        if (frames > 0L) synchronized(gapLock) { gapTotals[kind.ordinal] += frames }
        return true
    }

    private fun noteDropped(len: Int) {
        if (!carryGaps) return
        val frames = (len / frameBytes).toLong()
        synchronized(gapLock) {
            gapTotals[GapKind.DROP.ordinal] += frames
            pendingGap += frames
        }
    }

    private fun takePending(): Long = if (!carryGaps) 0L else synchronized(gapLock) { pendingGap.also { pendingGap = 0L } }

    private fun returnPending(frames: Long) { if (frames > 0L) synchronized(gapLock) { pendingGap += frames } }

    /**
     * Waits up to [timeoutMs] for the next chunk. Returns null when nothing arrived, or when the queue
     * has closed and everything already in it has been handed out. Call from the encoder thread only.
     */
    fun take(timeoutMs: Long): Chunk? {
        val chunk = ready.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: return null
        if (chunk === poison) {
            ready.offer(poison) // stays put, so every later take also ends
            return null
        }
        return chunk
    }

    /** Hands a chunk's buffer back for reuse. */
    fun recycle(chunk: Chunk) {
        if (chunk === poison || chunk.bytes === NO_BYTES) return
        pool.offer(chunk.bytes)
    }

    /** Stops further offers and releases a taker that is waiting on an empty queue; whatever gap or splice is pending becomes [tailGap] or [tailSplice]. */
    fun close() {
        synchronized(gapLock) {
            closed = true
            tailGap += pendingGap
            pendingGap = 0L
            tailSplice += pendingSplice
            pendingSplice = 0L
        }
        ready.offer(poison)
    }

    private companion object { val NO_BYTES = ByteArray(0) }
}
