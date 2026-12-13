/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.handoff.PcmChannelConverter
import com.baba.callvault.utils.AppLogger

/** The numbers the direct capture's reader and writer share. */
internal object DirectCaptureConfig {
    /** Match scrcpy's output so the muxed file is equivalent (48 kHz). */
    const val SAMPLE_RATE = 48_000
    const val READ_CHUNK_BYTES = 4096
    const val COMPOSITE_STAMP_EVERY = 25L

    /**
     * Chunks the reader may run ahead of the encoder: about 5 seconds at 21.3 ms a chunk, under 1 MB. It only has to cover a
     * transient: a stall this long is not an encoder hiccup, it is an encoder that has stopped.
     */
    const val QUEUE_CAPACITY_CHUNKS = 240

    /** About 1 s of backlog: healthy runs sit at 0-1, so anything near this is worth saying out loud. */
    const val QUEUE_DEPTH_WORTH_REPORTING = 48

    /** Overrun accounting runs every ~0.5 s; `getTimestamp` is cheap but not free. */
    const val LEDGER_SAMPLE_CHUNKS = 24

    /**
     * The smallest deficit that counts as loss (100 ms), whatever the ring size says. The ring is the honest tolerance (we legitimately
     * trail the hardware by up to its occupancy), but a device reporting an unusually small one would otherwise turn ordinary
     * scheduling jitter into a stream of overrun warnings.
     */
    const val MIN_TOLERANCE_FRAMES = 4_800

    /** The direct capture's queue: gaps are carried (the encoder writes the lost time as silence), and a frame is that of the capture's first shape. */
    fun newQueue(captureChannels: Int, capacityChunks: Int = QUEUE_CAPACITY_CHUNKS) =
        CaptureChunkQueue(READ_CHUNK_BYTES, capacityChunks, carryGaps = true, frameBytes = 2 * captureChannels)
}

/** What the reader counted about the time it lost, for the call's `direct gaps` line (numbers only). */
internal class ReadGapStats(
    val reopens: Int,
    val probes: Int,
    val deadFrames: Long,
    val unrecoveredMs: Long,
    val incidentsNotKeyed: Int,
) {
    val any: Boolean get() = reopens > 0 || probes > 0 || deadFrames > 0L || unrecoveredMs > 0L || incidentsNotKeyed > 0
}

/** What the session wants from the reader as it ends; the loop itself holds no session state. */
internal interface ReadLoopHost {
    /** The read-fault summary, once, as the loop leaves (only when something was counted). */
    fun readFaults(line: String)

    /** The composite's tail leaves before the queue closes (everything held is verified or zeroed), and its sink goes with it. */
    fun finishComposite()

    /** The reader will offer nothing more: the encoder may finish when the queue is empty. */
    fun readerFinished()

    /** The reader's own words on the capture (overruns, route changes, dropped chunks, backlog), published for the app to read after stop. */
    fun diagnostics(line: String)

    /** What the reader lost and recovered, once, as the loop leaves. */
    fun gaps(stats: ReadGapStats) {}
}

/**
 * Empties the `AudioRecord` ring and does nothing else (issue #28b), behind [CapturePort] so a script can drive it. When the record dies,
 * it releases it, reopens it while a call is up, and fills the time the stream was down with silence (BabApps #569, #571).
 *
 * **This loop must never wait while the record lives.** The ring holds ~80 ms; anything it waits for is audio Android discards silently. So a
 * chunk is read, handed to [queue], and the loop comes straight back. All the work that can stall (speaker detection, downmix, encode, mux, file
 * write) happens on the encoder thread behind the queue. Losses that happen anyway are counted: [RingOverrunLedger] compares frames the
 * hardware produced against frames read.
 *
 * **The loop never reads the audio mode, and never calls a binder.** [watch] does that on its own thread (BabApps #569 r4); the loop only asks it,
 * and an ask never blocks. A decision about a dead record keeps its decision point until a read that started after it completes ([AskKind]).
 *
 * **A dead record is never read in a spin.** Each failed read parks 20 ms; five failed reads in a row (a negative code) are a death, and a run
 * of reads that return 0 for 2 s is suspect. The record is kept while the mode forbids a reopen (it may come back by itself); otherwise it is
 * released first (so there are never two voice captures), then the loop waits on [time]'s latch (a burst back-off, then slow probes), makes a
 * pre-open decision before every attempt (a read that started after it, and the managed-call witness), and accrues the lost time as silence
 * once per tick while a call is up. See [CaptureReopenPolicy] for the schedule and its rates.
 */
internal class DirectReadLoop(
    private val slot: RecordSlot<Held>,
    private val queue: CaptureChunkQueue,
    private val driver: CompositeDriver?,
    private val host: ReadLoopHost,
    private val opener: CaptureOpener,
    private val watch: ModeWatch,
    private val time: ReaderTime,
    private val stopped: () -> Boolean,
    private val recoveryLog: CaptureRecoveryLog,
    /** Releases a record and says how that went: the release error, or null. Never throws. */
    private val dispose: (Held) -> Throwable? = { val e = it.port.stopAndRelease(); CaptureAudit.released(it.auditId, e); e },
    private val setPriority: () -> Unit = {},
) {
    private enum class Deaths { ERROR, ZERO }
    private enum class Attempt { RECOVERED, FAILED, EXIT }

    /** A dead or suspect record the gate would not let us decide about: kept and read gently (design §4). */
    private class Hold(val n: Int, val kind: Deaths, var why: String, val sinceMs: Long)

    /** What one gate tick learned: the gate's state (null when nothing readable), the words for the line, and whether the answer was only pending. */
    private class Tick(val state: GateState?, val why: String, val pending: Boolean)

    /** What a pre-open decided: open now, stop, or refuse for [why]; [nullSince] is when a null witness began to refuse. */
    private class Pre(val go: Boolean, val stop: Boolean, val why: String, val nullSince: Long?)

    private val pcm = ByteArray(DirectCaptureConfig.READ_CHUNK_BYTES)
    private val converted = ByteArray(2 * DirectCaptureConfig.READ_CHUNK_BYTES)
    private val tally = ReadFaultTally(sumLost = true, clipAt = { watch.callEndedAtMs })
    private val policy = CaptureReopenPolicy()
    private val routeLoss = RouteLossTally()
    private val incidents = DirectIncidents(recoveryLog)

    private lateinit var held: Held
    private var firstChannels = 2
    private var ledger = RingOverrunLedger(DirectCaptureConfig.SAMPLE_RATE, DirectCaptureConfig.MIN_TOLERANCE_FRAMES)
    private var unlisten: (() -> Unit)? = null
    private var framesRead = 0L
    private var chunksRead = 0L
    private var sinceSample = 0
    private var lastGoodMs = 0L
    private var loopStartMs = 0L
    private var errorStreak = 0
    private val freeLook = FreeLook()
    private var segmentUnproven = false
    private var audioRemainderFrames = 0L
    private var skippedMs = 0L
    private var routeChangesAtSegment = 0

    // The decision about a dead or suspect record (design §1.3): its decision point stays while it is open, and a kept record is asked again after a pause.
    private var decisionSinceMs: Long? = null
    private var hold: Hold? = null
    private var pendingRun: PendingRun? = null
    private var holdCheckedMs = Long.MIN_VALUE
    private var runKicked = false
    private var demanded = false

    // The gate as the last tick or decision left it, for the wait and the fill.
    private var lastState: GateState? = null
    private var lastWhy = ""
    private var lastTickMs = 0L
    private var endedSeenMs: Long? = null
    private var resumesSeen = 0
    private var resumeNote = false
    private var newCallTag = ""

    private var reopens = 0
    private var probes = 0
    private var deadFrames = 0L

    fun run() {
        val first = slot.current ?: return
        setPriority()
        held = first
        firstChannels = first.channels
        loopStartMs = time.nowMs()
        lastGoodMs = loopStartMs
        // We always trail the hardware by up to the ring's own occupancy; only a deficit LARGER than the ring means frames fell out of it.
        // The floor keeps an unusually small ring from crying wolf.
        ledger = RingOverrunLedger(DirectCaptureConfig.SAMPLE_RATE, maxOf(first.port.bufferSizeInFrames, DirectCaptureConfig.MIN_TOLERANCE_FRAMES))
        // #422, measure first: each routing change is set beside each new loss. Registration failing changes nothing about the capture.
        listen(first)
        policy.segmentStarted()

        try {
            while (!stopped()) {
                if (!step()) break
            }
        } finally {
            unlisten?.let { runCatching { it() } }
            // A gap still undecided is decided as nothing first, and a run still open is a lost run; the clip in the tally cuts both at the hang-up.
            pendingRun?.let { resolveRun(it, 0L, "mode-unreadable(closed)") }
            tally.noteNoAudio(time.nowMs())
            val unrecoveredMs = tally.openRunMs // a death never recovered: death to the end (cut at the hang-up)
            tally.closeOpenRunAsLost(time.nowMs())
            tally.summary()?.let { host.readFaults(it) }
            // A reader that threw must not leave its record open for the rest of the call: it takes it out itself (the stop path finds the slot empty).
            if (!stopped()) slot.take()?.let { release(it, "dead") }
            host.gaps(ReadGapStats(reopens, probes, deadFrames, unrecoveredMs, incidents.notKeyed))
            host.finishComposite()
            // The watch's last lines are written here, by the reader, and its thread is told to end (never joined).
            watch.finish()
            // In the finally (BabApps #432, S3 note): a read loop that threw must still tell the encoder that nothing more is coming.
            host.readerFinished()
            queue.close()
        }

        // Published for the app to read after stop(), because the log below only survives in a bug
        // report if the reporter had debug logging on before the call — see IRecorderService.
        host.diagnostics(
            listOfNotNull(
                ledger.summary()?.let { "overrunMs=${ledger.lostMillis} overruns=${ledger.overrunEvents}" },
                "routeChanges=${routeLoss.routeChanges} overrunsOnRoute=${routeLoss.onRoute} overrunsElsewhere=${routeLoss.elsewhere}".takeIf { routeLoss.routeChanges > 0 },
                "droppedChunks=${queue.droppedChunks}".takeIf { queue.droppedChunks > 0 },
                "peakBacklog=${queue.peakDepth}".takeIf { queue.peakDepth > DirectCaptureConfig.QUEUE_DEPTH_WORTH_REPORTING },
            ).joinToString(" "),
        )

        // Silent when the device kept up, which is the normal case on every phone we have.
        ledger.summary()?.let { AppLogger.w(TAG, it) }
        if (queue.droppedChunks > 0) {
            AppLogger.w(
                TAG,
                "Encoder backlog: ${queue.droppedChunks} chunk(s) dropped because the encode thread " +
                    "stayed more than ${DirectCaptureConfig.QUEUE_CAPACITY_CHUNKS} chunks behind (peak depth ${queue.peakDepth})",
            )
        } else if (queue.peakDepth > DirectCaptureConfig.QUEUE_DEPTH_WORTH_REPORTING) {
            AppLogger.i(TAG, "Encoder backlog peaked at ${queue.peakDepth} chunk(s), nothing lost")
        }
    }

    private fun listen(h: Held) {
        unlisten = h.port.onRoutingChanged { routeLoss.noteRouteChange(android.os.SystemClock.elapsedRealtime()) }
        routeChangesAtSegment = routeLoss.routeChanges
    }

    /** One read and what follows from it. False when the loop must end (a stop, or a recovery that was stopped). */
    private fun step(): Boolean {
        if (pendingRun != null) pollTicket(time.nowMs())
        val len = if (held.channels < firstChannels) DirectCaptureConfig.READ_CHUNK_BYTES / 2 else DirectCaptureConfig.READ_CHUNK_BYTES
        val read = held.port.read(pcm, len)
        val now = time.nowMs()
        if (read > 0) {
            // A run of failed reads that audio ends on the same record is closed as recovered (filled) BEFORE the tally sees the good read; a run that
            // was not closed there (the gate would not let us fill it) is closed by the good read as lost, once, so it cannot be closed as recovered later.
            if (tally.hasOpenRun) endRunOnSameRecord(now)
            tally.onRead(read, now)
            return onAudio(read, now)
        }
        if (tally.onRead(read, now)) {
            AppLogger.w(TAG, "Direct capture read failed: $read (${CaptureFaultLines.codeName(read)}); further failures are counted, not logged")
        }
        return onNoAudio(read, now)
    }

    private fun onAudio(read: Int, now: Long): Boolean {
        errorStreak = 0
        decisionSinceMs = null
        runKicked = false
        hold = null
        segmentUnproven = false
        if (demanded) { demanded = false; watch.demand(false) }
        lastGoodMs = now
        val frames = read / (2 * held.channels)
        framesRead += frames
        audioDeliveredMs(frames)
        val (buf, n) = toFirstShape(read)
        if (driver == null) {
            queue.offer(buf, n) // counted inside; never blocks
        } else {
            val pr = pendingRun
            val heldList = pr?.held
            if (pr != null && heldList != null && heldList.size < MAX_HELD_CHUNKS) {
                // The gap before this audio is not decided: the composite must see it BEFORE the audio, so the audio waits here (a copy, a bounded count), never the reader.
                heldList.add(HeldChunk(buf.copyOf(n), driver.readMoment()))
            } else {
                if (pr != null && heldList != null) resolveRun(pr, 0L, "mode-unreadable(late)") // too much held: decide as nothing now, and the held audio goes first
                pushComposite(buf, n, null)
            }
        }

        if (++sinceSample < DirectCaptureConfig.LEDGER_SAMPLE_CHUNKS) return true
        sinceSample = 0
        if (ledger.sample(framesRead, (time.nowMs() - loopStartMs) * 1_000_000L)) {
            routeLoss.noteNewLoss(android.os.SystemClock.elapsedRealtime())
            AppLogger.w(TAG, "Capture fell behind: ${ledger.lostMillis} ms of audio lost so far to ring overrun")
        }
        return true
    }

    /** One chunk through the composite driver, stamped with [nanos] (the moment it was read) or now. */
    private fun pushComposite(buf: ByteArray, n: Int, nanos: Long?) {
        val d = driver ?: return
        if (chunksRead++ % DirectCaptureConfig.COMPOSITE_STAMP_EVERY == 0L) d.refreshClock(runCatching { held.port.timestamp() }.getOrNull())
        offerComposed(if (nanos != null) d.push(buf, n, nanos) else d.push(buf, n))
    }

    /** Real audio to the budget and the free look, in whole milliseconds (the remainder of a frame count carries over, so nothing is lost to rounding). */
    private fun audioDeliveredMs(frames: Int) {
        audioRemainderFrames += frames
        val ms = audioRemainderFrames * 1000L / DirectCaptureConfig.SAMPLE_RATE
        audioRemainderFrames -= ms * DirectCaptureConfig.SAMPLE_RATE / 1000L
        policy.audioDelivered(ms)
        freeLook.audioDelivered(ms)
    }

    private fun demand(on: Boolean) {
        if (on == demanded) return
        demanded = on
        watch.demand(on)
    }

    /**
     * The record returned to audio after failed reads. A run shorter than the ring lost nothing and closes as recovered. A run of a ring or more
     * is filled, less the ring (it may have held the audio that arrives first), but only while a fresh read says a call is up; a run the gate would
     * not let us fill stays UNRECOVERED (the good read that follows closes it as lost) and says so in a keyed line.
     */
    private fun endRunOnSameRecord(now: Long) {
        if (segmentUnproven) { tally.closeRunRecovered(now, skippedMs); skippedMs = 0L; return } // the first audio of a reopened record: its start latency is not a gap
        // A port that reports no ring still gets the loop's tolerance floor, or every pause would be filled whole.
        val ringMs = maxOf(held.port.bufferSizeInFrames, DirectCaptureConfig.MIN_TOLERANCE_FRAMES) * 1000L / DirectCaptureConfig.SAMPLE_RATE
        val lostMs = now - lastGoodMs
        val kept = hold
        if (lostMs < ringMs) {
            tally.closeRunRecovered(now)
            if (kept != null) finishRun(kept, lostMs, 0L, "")
            return
        }
        // The stall is not a ring overrun as well: the ledger counts again from the next sample.
        ledger.rebaseline()
        // A session without a composite queues an undecided gap (design §5.2): the answer may be a moment away, and this loop never waits for it.
        if (driver != null) {
            // The partial slot is padded and pushed BEFORE the gap, so a gap never lands inside a slot; the pad is subtracted when the gap is decided.
            val end = driver.endRecord()
            offerComposed(end.parts)
            pendingRun = PendingRun(null, lostMs, ringMs, now, lastGoodMs, kept, end.padFrames, ArrayList())
            hold = null
            tally.closeRunAwaitingFill(now)
            pollTicket(now)
            return
        }
        val ticket = queue.addPendingGap(lostMs, 0L)
        if (ticket != null) {
            pendingRun = PendingRun(ticket, lostMs, ringMs, now, lastGoodMs, kept, 0L, null)
            hold = null
            tally.closeRunAwaitingFill(now)
            pollTicket(now)
            return
        }
        val answer = watch.ask(AskKind.RESUME, lastGoodMs + RUN_DEMAND_MS, now, now)
        val fresh = answer as? ModeAnswer.Fresh
        if (fresh != null) observeState(fresh.state, now, null)
        if (fresh == null || fresh.verdict != CallModeGate.Verdict.OPEN) {
            val why = fresh?.state?.why ?: "mode-unreadable(${(answer as? ModeAnswer.Unreadable)?.why ?: "late"})"
            finishRun(kept, lostMs, null, why)
            return
        }
        val filledMs = lostMs - ringMs
        addDead(filledMs * DirectCaptureConfig.SAMPLE_RATE / 1000L)
        finishRun(kept, lostMs, filledMs, "")
        tally.closeRunRecovered(now)
    }

    /** A gap queued for the encoder and not decided yet: the reader decides it from the next fresh read, or at the limit, from every park tick. */
    private class PendingRun(
        /** The queue's ticket (no composite), or null for a composite session, which holds the audio back instead ([held]). */
        val ticket: CaptureChunkQueue.GapTicket?,
        val lostMs: Long, val ringMs: Long, val resumeAtMs: Long, val lastGoodAtMs: Long, val kept: Hold?,
        /** The composite's padded frames of the slot closed for this gap (subtracted when the frames are decided). */
        val padFrames: Long,
        val held: ArrayList<HeldChunk>?,
    )

    /** A chunk the composite session read after a run ended and has not yet pushed (the gap before it is undecided), with the moment it was read. */
    private class HeldChunk(val bytes: ByteArray, val readNanos: Long)

    /** Decides the pending gap when a read that started after the run's start is in: filled less the ring on OPEN, nothing otherwise (and at the limit). */
    private fun pollTicket(now: Long) {
        val p = pendingRun ?: return
        val answer = watch.ask(AskKind.RESUME, p.lastGoodAtMs + RUN_DEMAND_MS, now, p.resumeAtMs)
        when (answer) {
            ModeAnswer.Pending -> return
            is ModeAnswer.Unreadable -> resolveRun(p, 0L, "mode-unreadable(${answer.why})")
            is ModeAnswer.Fresh -> {
                observeState(answer.state, now, null)
                if (answer.verdict == CallModeGate.Verdict.OPEN) resolveRun(p, (p.lostMs - p.ringMs).coerceAtLeast(0L), "") else resolveRun(p, 0L, answer.state.why)
            }
        }
    }

    /** One resolution, by CAS: the line says what really happened, so a ticket the encoder abandoned first is `late-encoder`, never "filled". */
    private fun resolveRun(p: PendingRun, filledMs: Long, why: String) {
        pendingRun = null
        val frames = (filledMs * DirectCaptureConfig.SAMPLE_RATE / 1000L - p.padFrames).coerceAtLeast(0L)
        val won = if (p.ticket != null) queue.resolveTicket(p.ticket, frames) else true
        val filled = won && filledMs > 0L
        if (p.held != null) {
            // The composite sees the gap, then the audio that waited, in the order it happened.
            if (filled) addDead(frames)
            for (c in p.held) pushComposite(c.bytes, c.bytes.size, c.readNanos)
        } else if (filled) {
            deadFrames += frames
        }
        tally.settleFill(filled)
        when {
            !won -> finishRun(p.kept, p.lostMs, null, "late-encoder", p.lastGoodAtMs)
            filledMs > 0L || why.isEmpty() -> finishRun(p.kept, p.lostMs, filledMs, "", p.lastGoodAtMs)
            else -> finishRun(p.kept, p.lostMs, null, why, p.lastGoodAtMs)
        }
    }

    /** Says what became of a run on the same record that a good read ended: the kept record's line (it returned), or a short-gap line. [filledMs] null = not filled, [why] says why. */
    private fun finishRun(kept: Hold?, lostMs: Long, filledMs: Long?, why: String, lastGoodAtMs: Long = lastGoodMs) {
        if (kept != null) {
            incidents.hold(kept.n, kept.kind.word(), kept.why, "returned", " lostMs=$lostMs filledMs=${filledMs ?: 0L}")
            hold = null
            return
        }
        incidents.shortGap(incidents.next(), lastGoodAtMs - loopStartMs, lostMs, filledMs, why)
    }

    private fun Deaths.word() = if (this == Deaths.ERROR) "error" else "zero"

    private fun onNoAudio(read: Int, now: Long): Boolean {
        // A stop (or the start of one) is never read as a death.
        if (stopped()) return false
        if (read < 0) errorStreak++ else errorStreak = 0
        val runMs = now - lastGoodMs
        if (!runKicked && runMs >= RUN_DEMAND_MS) {
            // A run this long may be filled when it ends: a read inside it has to exist by then.
            runKicked = true
            demand(true)
            watch.ask(AskKind.RESUME, lastGoodMs + RUN_DEMAND_MS, now, now)
        }
        if (read < 0 && errorStreak >= CaptureReopenPolicy.DEATH_ERROR_READS) {
            if (decide(now, Deaths.ERROR)) return handleDeath(Deaths.ERROR, read, now)
        } else if (read == 0 && runMs >= CaptureReopenPolicy.ZERO_RUN_SUSPECT_MS && decide(now, Deaths.ZERO)) {
            return handleDeath(Deaths.ZERO, read, now)
        }
        return !time.park(parkMs(read, runMs))
    }

    /** A kept record is read gently (design §4): 20 ms for a read of 0 always, and for a negative read 20 ms for the first second of the run, then 250 ms. */
    private fun parkMs(read: Int, runMs: Long): Long =
        if (hold != null && read < 0 && runMs >= CaptureReopenPolicy.KEPT_FAST_MS) CaptureReopenPolicy.KEPT_SLOW_MS else CaptureReopenPolicy.FAILED_READ_PARK_MS

    /**
     * Whether a dead (or suspect) record may be decided about now (design §3.1). The watch is asked with a decision point that stays while it is
     * open: a late read answers it. OPEN, and for an error death NOT_YET, ENDING and ENDED, mean yes: the flow releases the record and reopens or
     * waits. A zero run needs OPEN: a ring is not a reason to reopen. MODE_REFUSED and an unreadable answer mean no: the record is KEPT and read
     * gently (native restore may bring it back), one line per reason, and the gate is asked again after [HOLD_RECHECK_MS]. Pending writes nothing.
     */
    private fun decide(now: Long, kind: Deaths): Boolean {
        if (hold != null && now - holdCheckedMs < HOLD_RECHECK_MS) return false
        demand(true)
        val since = decisionSinceMs ?: now.also { decisionSinceMs = it }
        val answer = watch.ask(AskKind.DECISION, maxOf(lastGoodMs, since), now, since)
        if (answer === ModeAnswer.Pending) return false
        if (answer is ModeAnswer.Unreadable) {
            keep(kind, "mode-unreadable(${answer.why})", now)
            return false
        }
        val fresh = answer as ModeAnswer.Fresh
        decisionSinceMs = null
        observeState(fresh.state, now, null)
        if (fresh.verdict == CallModeGate.Verdict.MODE_REFUSED && fresh.state.witnessRefusal != null) watch.noteRefusal(fresh.startedAtMs)
        val yes = when (fresh.verdict) {
            CallModeGate.Verdict.OPEN -> true
            CallModeGate.Verdict.NOT_YET, CallModeGate.Verdict.ENDING, CallModeGate.Verdict.ENDED -> kind == Deaths.ERROR
            CallModeGate.Verdict.MODE_REFUSED -> false
        }
        if (yes) { lastState = fresh.state; lastWhy = fresh.state.why; lastTickMs = now; return true }
        keep(kind, fresh.state.why, now, ended = fresh.verdict == CallModeGate.Verdict.ENDED)
        return false
    }

    /** The record stays where it is, still the one capture; one keyed line per reason, in place. */
    private fun keep(kind: Deaths, why: String, now: Long, ended: Boolean = false) {
        holdCheckedMs = now
        val outcome = if (ended) "ended" else "kept"
        val tail = if (ended) "" else " at=${lastGoodMs - loopStartMs}"
        val h = hold
        if (h == null) {
            val fresh = Hold(incidents.next(), kind, why, now)
            hold = fresh
            incidents.hold(fresh.n, kind.word(), why, outcome, tail)
        } else if (h.why != why) {
            h.why = why
            incidents.hold(h.n, h.kind.word(), why, outcome, tail)
        }
    }

    /** One release, whatever it does: a failure (the release threw, or reported an error) is one plain line with its class name and where it happened. */
    private fun release(h: Held, where: String) {
        val failure = runCatching { dispose(h) }.fold({ it }, { it }) ?: return
        recoveryLog.note("direct release failed", "${failure.javaClass.simpleName} where=$where")
    }

    /** Releases the dead record, then reopens or probes until a record is back (true), or a stop comes (false). */
    private fun handleDeath(kind: Deaths, code: Int, now: Long): Boolean {
        pendingRun?.let { resolveRun(it, 0L, "mode-unreadable(late)") } // an undecided gap is decided as nothing before anything else happens
        val t0 = lastGoodMs
        // One free look per run of audio; once spent, a zero run on a record that never gave audio is a budgeted death like any other.
        val free = kind == Deaths.ZERO && freeLook.spend()
        policy.died()
        val kept = hold
        hold = null
        val n = kept?.n ?: incidents.next()
        if (kept == null) {
            val route = if (routeLoss.routeChanges > routeChangesAtSegment) "changed" else "same"
            incidents.death(n, code, t0 - loopStartMs, route, kind.word(), free)
        } else {
            incidents.hold(n, kind.word(), kept.why, "released", " after=${now - kept.sinceMs} code=$code(${CaptureFaultLines.codeName(code)})")
        }
        unlisten?.let { runCatching { it() } }
        unlisten = null
        // 2: the old record is ALWAYS gone before any open (never two voice captures). A stop that took it first means this is a stop.
        val mine = slot.take(held) ?: return false
        release(mine, if (kept != null) "kept" else "dead")
        val span = DeadSpan(t0)
        if (driver != null) {
            val end = driver.endRecord()
            offerComposed(end.parts)
            span.owePad(end.padFrames)
        }
        newCallTag = ""
        resumeNote = false
        skippedMs = 0L
        return recover(n, span, free)
    }

    private fun recover(n: Int, span: DeadSpan, freeFirst: Boolean): Boolean {
        var free = freeFirst
        var attempts = 0
        while (true) {
            val probe = !free && policy.isProbeNext
            if (!wait(if (free) 0L else policy.nextWaitMs(), span)) return false
            // The attempt is pending until a read that started after this decision says a call is up; a closed gate is not an attempt and wakes nothing else.
            if (!gateWait(n, span, attempts)) return false
            if (!free) policy.attemptMade()
            free = false
            attempts++
            when (attempt(n, span, attempts, probe)) {
                Attempt.RECOVERED -> return true
                Attempt.EXIT -> return false
                Attempt.FAILED -> Unit
            }
        }
    }

    /** Waits [ms] in ticks of at most a second; each tick asks the gate and accrues the dead time. False when a stop released the wait. */
    private fun wait(ms: Long, span: DeadSpan): Boolean {
        if (ms <= 0L) return !stopped()
        var remaining = ms
        while (remaining > 0L) {
            val slice = minOf(remaining, tickMs())
            if (time.park(slice)) return false
            remaining -= slice
            tick(span)
        }
        return true
    }

    /** One second while the call may still come back; [WatchTimes.ENDED_PROBE_MS] once it has been over for longer than the fast window. */
    private fun tickMs(): Long {
        val ended = endedSeenMs ?: return CaptureReopenPolicy.TICK_MS
        return if (time.nowMs() - ended >= DirectModeWatch.ENDED_FAST_MS) DirectModeWatch.ENDED_PROBE_MS else CaptureReopenPolicy.TICK_MS
    }

    /** Blocks (in timed parks) until a pre-open says open now (true), or a stop comes (false). Lines say why not, once per change of reason. */
    private fun gateWait(n: Int, span: DeadSpan, attempts: Int): Boolean {
        var noted: String? = null
        var nullSince: Long? = null
        var state = lastState
        var why = lastWhy
        var pending = false
        var ready = false
        while (ready != true) {
            if (stopped()) return false
            if (resumeNote) { resumeNote = false; why = "call-resumed" }
            if (state != null && state.verdict == CallModeGate.Verdict.OPEN) {
                val pre = preopen(nullSince)
                if (pre.stop) return false
                nullSince = pre.nullSince
                if (pre.go) ready = true else why = pre.why
            }
            if (ready) continue
            if (why.isNotEmpty() && why != noted) {
                noted = why
                val outcome = if (state?.verdict == CallModeGate.Verdict.ENDED) "ended" else "waiting"
                incidents.reopen(n, attempts, "gate($why)", outcome, span.coveredMs, newCallTag)
            }
            if (time.park(if (pending) CaptureReopenPolicy.FAILED_READ_PARK_MS else tickMs())) return false
            val t = tick(span)
            state = t.state
            why = t.why
            pending = t.pending
        }
        return true
    }

    /** One gate tick: asks the watch about the second just gone, accrues the dead time while a call is up, and remembers the answer. */
    private fun tick(span: DeadSpan): Tick {
        val now = time.nowMs()
        val since = lastTickMs
        val answer = watch.ask(AskKind.DECISION, since, now, since)
        val pending = answer === ModeAnswer.Pending
        if (!pending) lastTickMs = now
        val state = (answer as? ModeAnswer.Fresh)?.state
        lastState = state
        pollTicket(now)
        lastWhy = when {
            state != null -> state.why
            answer is ModeAnswer.Unreadable -> "mode-unreadable(${answer.why})"
            else -> ""
        }
        if (state != null) observeState(state, now, span)
        when (state?.verdict) {
            CallModeGate.Verdict.ENDED -> Unit // the call ended here: the run stops growing, nothing more is filled
            CallModeGate.Verdict.OPEN -> { tally.noteNoAudio(now); accrue(span, now) }
            else -> tally.noteNoAudio(now) // the call may still be up: the unrecovered run goes on, nothing is filled until a read says a call is up
        }
        return Tick(state, lastWhy, pending)
    }

    /**
     * What the gate's state changes: when the call is seen ended or back (a revoke, design §3.3). If the paused span was not one call (Telecom said
     * the managed call was gone, or could not be read) it is NOT filled: silence between two calls would be a lie. It is counted as lost only
     * when the answer was unknown.
     */
    private fun observeState(state: GateState, now: Long, span: DeadSpan?) {
        if (state.verdict == CallModeGate.Verdict.ENDED) { if (endedSeenMs == null) endedSeenMs = now } else endedSeenMs = null
        if (state.resumes <= resumesSeen) return
        resumesSeen = state.resumes
        val r = state.lastResume ?: return
        resumeNote = true
        newCallTag = when (r.managed) {
            ManagedSpan.TRUE -> ""
            ManagedSpan.FALSE -> " new-call=yes"
            ManagedSpan.UNKNOWN -> " new-call=unknown"
        }
        if (span != null && r.managed != ManagedSpan.TRUE) skippedMs += span.skipTo(now)
        hold?.let { incidents.hold(it.n, it.kind.word(), it.why, "call-resumed", "") }
    }

    /**
     * The pre-open decision (design §1.3): a read that STARTED after this moment must say OPEN, and the managed-call witness must not say the call is
     * gone (W-d'). The wait is a fixed count of short parks, so it is bounded: past [PREOPEN_POLLS] the answer is a refusal and the next gate tick decides afresh.
     */
    private fun preopen(nullSince: Long?): Pre {
        val decisionMs = time.nowMs()
        for (poll in 0..PREOPEN_POLLS) {
            val now = time.nowMs()
            // A read that STARTED after the decision (strictly): a sample taken at the very instant of the decision never carried the witness, which is only read for a request that was already there.
            val answer = watch.ask(AskKind.PREOPEN, decisionMs + 1L, now, decisionMs)
            if (answer is ModeAnswer.Fresh) return judge(answer, nullSince, now)
            if (answer is ModeAnswer.Unreadable) return Pre(false, false, "mode-unreadable(${answer.why})", nullSince)
            if (time.park(CaptureReopenPolicy.FAILED_READ_PARK_MS)) return Pre(false, true, "", nullSince)
        }
        return Pre(false, false, "mode-unreadable(timeout)", nullSince)
    }

    private fun judge(f: ModeAnswer.Fresh, nullSince: Long?, now: Long): Pre {
        observeState(f.state, now, null)
        if (f.verdict != CallModeGate.Verdict.OPEN) return Pre(false, false, f.state.why, null)
        return when (PreopenCheck.decide(f, nullSince?.let { now - it } ?: 0L)) {
            PreopenCheck.Result.ALLOW, PreopenCheck.Result.ALLOW_NEVER_ANSWERED -> Pre(true, false, "", null)
            PreopenCheck.Result.ALLOW_NULL_TIMEOUT -> Pre(true, false, "", null)
            PreopenCheck.Result.REFUSE_FALSE -> { watch.noteRefusal(f.startedAtMs); Pre(false, false, "witness-refused(managed=false)", null) }
            PreopenCheck.Result.WAIT_NULL -> { watch.noteRefusal(f.startedAtMs); Pre(false, false, "witness-refused(managed=null)", nullSince ?: now) }
        }
    }

    private fun accrue(span: DeadSpan, now: Long) {
        for (frames in span.take(now)) addDead(frames)
    }

    private fun addDead(frames: Long) {
        deadFrames += frames
        if (driver == null) queue.addGap(frames, CaptureChunkQueue.GapKind.DEAD) else offerComposed(driver.gap(frames))
    }

    /** One open, install, start. Whoever takes the record out of the slot releases it, exactly once. */
    private fun attempt(n: Int, span: DeadSpan, attempts: Int, probe: Boolean): Attempt {
        // A stop that landed after the gate opened nothing yet: no open at all (design D12). One that lands during the open is refused at the install.
        if (stopped()) return Attempt.EXIT
        val openResult = runCatching { opener.open(firstChannels) }
        val openError = openResult.exceptionOrNull()
        if (openError != null) AppLogger.w(TAG, "Direct capture reopen: open threw ${openError.javaClass.simpleName}")
        val opened = openResult.getOrNull() ?: return failed(n, attempts, stepWord("open", openError), span, probe)
        val fresh = Held(opened.port, CaptureAudit.opened("direct capture reopen (ch=${opened.channels})"), opened.channels)
        // Installed only while no stop has begun; a refused record is released by the slot, and start is never called on it.
        if (!slot.install(fresh) { !stopped() }) return Attempt.EXIT
        val startError = runCatching { opener.start(opened.port) }.exceptionOrNull()
        if (startError != null) return failedAfterInstall(fresh, n, attempts, stepWord("start", startError), span, probe)
        if (!opened.port.isRecording) return failedAfterInstall(fresh, n, attempts, "state", span, probe)
        recovered(fresh, n, span, attempts, probe)
        return Attempt.RECOVERED
    }

    /** L2's `last=` for a failed step: the step, and the class of what it threw (a simple name, never a message; design D10). */
    private fun stepWord(step: String, error: Throwable?): String = if (error == null) step else "$step(${error.javaClass.simpleName})"

    private fun failedAfterInstall(fresh: Held, n: Int, attempts: Int, why: String, span: DeadSpan, probe: Boolean): Attempt {
        // Null: the stop won and released it (or will); this is not a failed attempt.
        val mine = slot.take(fresh) ?: return Attempt.EXIT
        release(mine, "reopen")
        return failed(n, attempts, why, span, probe)
    }

    private fun failed(n: Int, attempts: Int, why: String, span: DeadSpan, probe: Boolean): Attempt {
        incidents.reopen(n, attempts, why, if (policy.isProbeNext || probe) "probing" else "retrying", span.coveredMs, newCallTag)
        return Attempt.FAILED
    }

    private fun recovered(fresh: Held, n: Int, span: DeadSpan, attempts: Int, probe: Boolean) {
        val now = time.nowMs()
        accrue(span, now) // the last part, before the first chunk of the new record
        ledger.rebaseline()
        driver?.newRecord()
        chunksRead = 0L
        sinceSample = 0
        val channelsNote = if (fresh.channels != firstChannels) " ch=${held.channels}>${fresh.channels}" else ""
        held = fresh
        errorStreak = 0
        lastGoodMs = now
        // The run stays open and the segment unproven until the new record gives real audio: a record that opens and only reads 0 is not a recovery.
        policy.segmentStarted()
        segmentUnproven = true
        if (probe) probes++ else reopens++
        listen(fresh)
        incidents.reopen(n, attempts, "ok", "recovered", span.coveredMs, channelsNote + newCallTag)
    }

    /** The first shape is the encoder's: a record that came back with another channel count is converted, never pinned or stopped (#264). */
    private fun toFirstShape(read: Int): Pair<ByteArray, Int> {
        if (held.channels == firstChannels) return pcm to read
        val n = PcmChannelConverter.convert(pcm, read, held.channels, firstChannels, converted)
        return converted to n
    }

    /** The composite's output into the queue: PCM in chunk-sized pieces; a lost span as a gap (BabApps #571, so it is written as silence and the meter sees a gap, never a run of zeros). */
    private fun offerComposed(parts: List<DrivenPart>) = Companion.offerComposed(queue, parts)

    companion object {
        private const val TAG = "CV:DirectCapture"

        /** A kept record's gate is asked again this often (the asks are answered from the watch's snapshot; nothing is read from the system here). */
        private const val HOLD_RECHECK_MS = 250L

        /** A run of failed reads this long turns the watch's demand on and asks once, so a read inside the run exists when the run ends (design §1.2). */
        private const val RUN_DEMAND_MS = 40L

        /** A composite session holds at most this many chunks (about 3.4 s) back while a gap is undecided; past it the gap is decided as nothing. */
        private const val MAX_HELD_CHUNKS = 160

        /** The pre-open waits at most this many 20 ms parks for a read that started after it (4.5 s, [DirectModeWatch.PREOPEN_LIMIT_MS]). */
        private const val PREOPEN_POLLS = (DirectModeWatch.PREOPEN_LIMIT_MS / CaptureReopenPolicy.FAILED_READ_PARK_MS).toInt()

        /** The composite's output into [queue] (also used by the session for the composite's tail). */
        fun offerComposed(queue: CaptureChunkQueue, parts: List<DrivenPart>) {
            val chunk = DirectCaptureConfig.READ_CHUNK_BYTES
            for (part in parts) when (part) {
                is DrivenPart.Pcm -> {
                    var off = 0
                    while (off < part.bytes.size) {
                        val n = minOf(chunk, part.bytes.size - off)
                        queue.offer(if (off == 0 && n == part.bytes.size) part.bytes else part.bytes.copyOfRange(off, off + n), n)
                        off += n
                    }
                }
                is DrivenPart.Gap -> queue.addGap(part.frames, CaptureChunkQueue.GapKind.COMPOSITE)
                is DrivenPart.Splice -> queue.addSplice(part.frames)
                is DrivenPart.Swap -> {}
            }
        }
    }
}
