/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/** A resume the gate reported whose down span was not shown to be one call (design D7): no fill may cross it. */
internal class Crossing(
    /** ` new-call=yes` or ` new-call=unknown`, for the lines. */
    val tag: String,
    val downStartMs: Long,
    /** L when the down span began: with E FALSE, only the time before it is the first call's. */
    val endOfFirstMs: Long?,
    val resumeSampleMs: Long,
    /** When the reader saw the resume: a dead span is skipped up to here. */
    val observedAtMs: Long,
    val evidence: ManagedSpan,
)

/** What a pending decision needs from the reader that owns it (reader thread only). */
internal interface RunHost {
    /** One chunk the composite session held back, pushed now, stamped with the moment it was read. */
    fun pushHeld(bytes: ByteArray, readNanos: Long)

    /** [frames] of silence for a filled part at the current position (composite or queue), counted as dead time. */
    fun fill(frames: Long)

    /** [frames] of silence a resolved ticket carries: counted as dead time, not queued again. */
    fun countDead(frames: Long)

    /** [frames] of call time marked at the current position, no file time (composite or queue, design D3). */
    fun mark(frames: Long)

    /** The part's L3/L4 line: [filledMs] null = not filled, [why] says why. */
    fun finished(p: SameRecordRuns.Part, filledMs: Long?, why: String)

    /** The gate state a fresh answer carried (crossings, the ledger, the ENDED clock). */
    fun observe(state: GateState, nowMs: Long)

    /** The crossing that overlaps `[startMs, endMs]`, taken (applied once), or null. */
    fun takeCrossing(startMs: Long, endMs: Long): Crossing?

    /** The composite's clock was re-based: the next live chunk refreshes the stamp. */
    fun resynced()
}

/**
 * The same-record runs that wait for their RESUME answer (BabApps #569 r7, design D1, D3, D5-D7). One pending decision holds up to
 * [MAX_JOINED_RUNS] parts in order; a run that ends while it is pending joins it, and nothing of the earlier parts changes. Each part is answered by
 * its own fresh read and resolves on its own (a part past its own limit alone, as the watch's `late`); only four exits settle the whole decision:
 * a 5th run, the held cap, a death and the reader's `finally` ([settle]). File order: part 1's gap or marker, part 1's held audio, part 2's, then
 * live audio. Reader thread only.
 */
internal class SameRecordRuns(
    private val queue: CaptureChunkQueue,
    private val driver: CompositeDriver?,
    private val watch: ModeWatch,
    private val tally: ReadFaultTally,
    private val ledger: HeldBackLedger,
    private val host: RunHost,
) {
    /** One run of a ring or more that ended with audio on the same record. [startMs] is the last good read before it, [endMs] the read that ended it. */
    class Part(
        val ticket: CaptureChunkQueue.GapTicket?,
        val startMs: Long,
        val endMs: Long,
        val ringMs: Long,
        val kept: DirectReadLoop.Hold?,
        val endNanos: Long,
        /** Frames read from the current record before this part's first held chunk (design D5). */
        val recordFrames: Long,
        val bucket: ReadFaultTally.RunBucket?,
    ) {
        var heldBackMs = 0L
        val lostMs: Long get() = endMs - startMs
        internal val held: ArrayList<HeldChunk> = ArrayList()
    }

    /** A chunk the composite session read after a run ended and has not yet pushed, with the moment it was read. */
    class HeldChunk(val bytes: ByteArray, val readNanos: Long)

    private val parts = ArrayDeque<Part>()
    private var heldCount = 0

    val isPending: Boolean get() = parts.isNotEmpty()

    /** S1: a run ended. A 5th part settles the pending decision first (as `late`), then starts a new one. */
    fun makeRoom(nowMs: Long) {
        if (parts.size >= MAX_JOINED_RUNS) settle("late", nowMs)
    }

    fun runEnded(p: Part, nowMs: Long) {
        parts.addLast(p)
        poll(nowMs)
    }

    /** A part that cannot wait (no ticket could be queued): decided now by the read in hand, or as `late` when none has finished yet. */
    fun decideNow(p: Part, nowMs: Long) {
        val answer = watch.ask(AskKind.RESUME, p.startMs + RUN_DEMAND_MS, nowMs, nowMs)
        resolve(p, if (answer === ModeAnswer.Pending) ModeAnswer.Unreadable("late") else answer, nowMs)
    }

    /** S4: resolves the head part while its own answer is in, then the next; a Pending answer stops (the parts behind wait for their own). */
    fun poll(nowMs: Long) {
        repeat(parts.size) {
            val head = parts.firstOrNull() ?: return
            val answer = if (nowMs - head.endMs >= DirectModeWatch.RESUME_LIMIT_MS) ModeAnswer.Unreadable("late")
                else watch.ask(AskKind.RESUME, head.startMs + RUN_DEMAND_MS, nowMs, head.endMs)
            if (answer === ModeAnswer.Pending) return
            take(head)
            resolve(head, answer, nowMs)
        }
    }

    /** One of the four exits: every part still waiting is resolved as Unreadable([reason]), every held chunk pushed in order. */
    fun settle(reason: String, nowMs: Long) {
        poll(nowMs)
        repeat(parts.size) {
            val head = parts.first()
            take(head)
            resolve(head, ModeAnswer.Unreadable(reason), nowMs)
        }
    }

    /** S3: a composite chunk read while a decision is pending waits with the newest part. False at the held cap (the caller settles first). */
    fun hold(bytes: ByteArray, n: Int, readNanos: Long): Boolean {
        val last = parts.lastOrNull() ?: return false
        if (driver == null || heldCount >= MAX_HELD_CHUNKS) return false
        last.held += HeldChunk(bytes.copyOf(n), readNanos)
        heldCount++
        return true
    }

    private fun take(p: Part) {
        parts.removeFirst()
        heldCount -= p.held.size
    }

    /** Fill (OPEN, or ENDING with a pause Telecom held, design D6) unless a crossing overlaps; otherwise the missing-span rule (D3, D7). */
    private fun resolve(p: Part, answer: ModeAnswer, nowMs: Long) {
        val fresh = answer as? ModeAnswer.Fresh
        if (fresh != null) host.observe(fresh.state, nowMs)
        val crossing = host.takeCrossing(p.startMs, p.endMs)
        val tag = crossing?.tag ?: ""
        val why = (fresh?.state?.why ?: "mode-unreadable(${(answer as? ModeAnswer.Unreadable)?.why ?: "late"})") + tag
        val up = watch.upFacts(nowMs)
        val spanEnd = p.endMs - p.ringMs // the ring holds audio from the end of the stall
        if (crossing == null && fresh != null && fills(fresh) && (up.firstInCallMs ?: p.startMs) <= p.startMs) {
            write(p, filledMs = (p.lostMs - p.ringMs).coerceAtLeast(0L), markedMs = 0L, why = "")
            return
        }
        val markedMs = when {
            crossing == null -> {
                val m = MissingSpan.mark(p.startMs, spanEnd, up)
                ledger.hold(m, up)
                p.heldBackMs = m.heldMs
                m.markedMs
            }
            crossing.evidence == ManagedSpan.FALSE -> (minOf(spanEnd, crossing.endOfFirstMs ?: p.startMs) - p.startMs).coerceAtLeast(0L)
            else -> (spanEnd - p.startMs).coerceAtLeast(0L)
        }
        write(p, filledMs = null, markedMs = markedMs, why = why)
    }

    private fun fills(f: ModeAnswer.Fresh): Boolean =
        f.verdict == CallModeGate.Verdict.OPEN || (f.verdict == CallModeGate.Verdict.ENDING && f.state.pauseManaged == ManagedSpan.TRUE)

    /** The part's gap or marker goes in at its place, then the audio that waited; the line says what really happened. */
    private fun write(p: Part, filledMs: Long?, markedMs: Long, why: String) {
        if (driver != null) {
            writeComposite(p, filledMs, markedMs)
        } else {
            val won = writeQueue(p, filledMs, markedMs)
            if (!won) {
                // The encoder gave up on the ticket first: the reader marks it with its own answer (design D3 row i), never fills it.
                val late = if (filledMs == null) markedMs else {
                    val up = watch.upFacts(p.endMs)
                    val m = MissingSpan.mark(p.startMs, p.endMs - p.ringMs, up)
                    ledger.hold(m, up)
                    p.heldBackMs = m.heldMs
                    m.markedMs
                }
                host.mark(MissingSpan.frames(late))
                tally.settleFill(p.bucket, false, late)
                host.finished(p, null, "late-encoder")
                return
            }
        }
        tally.settleFill(p.bucket, filledMs != null && filledMs > 0L, markedMs)
        host.finished(p, filledMs, why)
    }

    private fun writeQueue(p: Part, filledMs: Long?, markedMs: Long): Boolean {
        val fillFrames = filledMs?.let { MissingSpan.frames(it) } ?: 0L
        val markFrames = if (filledMs == null) MissingSpan.frames(markedMs) else 0L
        val ticket = p.ticket
        if (ticket == null) {
            if (fillFrames > 0L) host.fill(fillFrames) else host.mark(markFrames)
            return true
        }
        if (!queue.resolveTicket(ticket, fillFrames, marked = markFrames)) return false
        host.countDead(fillFrames) // the ticket carries the silence; only the count is the reader's
        return true
    }

    private fun writeComposite(p: Part, filledMs: Long?, markedMs: Long) {
        val d = driver ?: return
        // The partial slot is padded and pushed BEFORE the gap, so a gap never lands inside a slot; the pad is subtracted from the part.
        val end = d.endRecord(p.endNanos)
        DirectReadLoop.offerComposed(queue, end.parts)
        if (filledMs != null) host.fill(MissingSpan.frames(filledMs, end.padFrames)) else host.mark(MissingSpan.frames(markedMs, end.padFrames))
        d.resync(p.recordFrames)
        host.resynced()
        for (c in p.held) host.pushHeld(c.bytes, c.readNanos)
    }

    companion object {
        /** At most this many runs join one pending decision (design D1). */
        const val MAX_JOINED_RUNS = 4

        /** A composite session holds at most this many chunks (about 3.4 s) back across all parts; past it the decision is settled. */
        const val MAX_HELD_CHUNKS = 160

        /** A RESUME answer must come from a read that started at least this long after the part's run began (design §1.2). */
        const val RUN_DEMAND_MS = 40L
    }
}
