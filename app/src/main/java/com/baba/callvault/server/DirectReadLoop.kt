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
 * **A dead record is never read in a spin.** Each failed read parks 20 ms; five failed reads in a row (a negative code) are a death, and a run
 * of reads that return 0 for 2 s is suspect. The dead record is released first (so there are never two voice captures), then the reader waits
 * on [time]'s latch (a burst back-off, then slow probes), asks [modeReader] before every attempt whether a call is up ([LegacyModeGate]), and
 * accrues the lost time as silence once per tick while it is. See [CaptureReopenPolicy] for the schedule and its rates.
 */
internal class DirectReadLoop(
    private val slot: RecordSlot<Held>,
    private val queue: CaptureChunkQueue,
    private val driver: CompositeDriver?,
    private val host: ReadLoopHost,
    private val opener: CaptureOpener,
    private val modeReader: () -> Int?,
    private val time: ReaderTime,
    private val stopped: () -> Boolean,
    private val recoveryLog: CaptureRecoveryLog,
    private val dispose: (Held) -> Unit = { it.port.stopAndRelease(); CaptureAudit.released(it.auditId) },
    /** Tells the mode cache the reader needs fresh samples (a dead record has to be decided about) or no longer does. */
    private val modeNeeded: (Boolean) -> Unit = {},
    /** True once the cache has seen `IN_CALL`: a session that never reads the mode while healthy still knows a call was up before a hang-up. */
    private val inCallEver: () -> Boolean = { false },
    private val setPriority: () -> Unit = {},
) {
    private enum class Deaths { ERROR, ZERO }
    private enum class Attempt { RECOVERED, FAILED, EXIT }

    private val pcm = ByteArray(DirectCaptureConfig.READ_CHUNK_BYTES)
    private val converted = ByteArray(2 * DirectCaptureConfig.READ_CHUNK_BYTES)
    private val tally = ReadFaultTally()
    private val policy = CaptureReopenPolicy()
    private val gate = LegacyModeGate(hasComposite = driver != null)
    private val routeLoss = RouteLossTally()

    private lateinit var held: Held
    private var firstChannels = 2
    private var ledger = RingOverrunLedger(DirectCaptureConfig.SAMPLE_RATE, DirectCaptureConfig.MIN_TOLERANCE_FRAMES)
    private var unlisten: (() -> Unit)? = null
    private var framesRead = 0L
    private var chunksRead = 0L
    private var sinceSample = 0
    private var lastGoodMs = 0L
    private var lastModeMs = 0L
    private var loopStartMs = 0L
    private var errorStreak = 0
    private var zeroReopenTried = false
    private var segmentUnproven = false
    private var modeWanted = false
    private var heldKey: String? = null
    private var heldCheckedMs = Long.MIN_VALUE
    private var routeChangesAtSegment = 0
    private var lastVerdict = LegacyModeGate.Verdict.NOT_YET

    private var incidents = 0
    private var incidentsNotKeyed = 0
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
        // One read of the mode at the start: it tells a call that is up from a ring, so a hang-up seen later is a hang-up.
        observeMode(loopStartMs)
        policy.segmentStarted(loopStartMs)
        lastModeMs = loopStartMs

        try {
            while (!stopped()) {
                if (!step()) break
            }
        } finally {
            unlisten?.let { runCatching { it() } }
            if (!gate.ended) tally.noteNoAudio(time.nowMs())
            tally.summary()?.let { host.readFaults(it) }
            // A reader that threw must not leave its record open for the rest of the call: it takes it out itself (the stop path finds the slot empty).
            if (!stopped()) slot.take()?.let { runCatching { dispose(it) } }
            host.gaps(ReadGapStats(reopens, probes, deadFrames, tally.openRunMs, incidentsNotKeyed))
            host.finishComposite()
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

    /** One read and what follows from it. False when the loop must end (a stop, or the call ended while the record is dead). */
    private fun step(): Boolean {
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
        zeroReopenTried = false // the free look at a zero run comes back only with real audio
        heldKey = null
        if (segmentUnproven) { segmentUnproven = false; policy.segmentStarted(now) } // a reopened record's segment starts with its first audio
        if (modeWanted) { modeWanted = false; modeNeeded(false) }
        lastGoodMs = now
        framesRead += read / (2 * held.channels)
        val (buf, n) = toFirstShape(read)
        if (driver == null) {
            queue.offer(buf, n) // counted inside; never blocks
        } else {
            if (chunksRead++ % DirectCaptureConfig.COMPOSITE_STAMP_EVERY == 0L) driver.refreshClock(runCatching { held.port.timestamp() }.getOrNull())
            offerComposed(driver.push(buf, n))
            // A composite session reads the mode once a second for the whole call: the gate's continuity depends on it (see LegacyModeGate).
            if (now - lastModeMs >= CaptureReopenPolicy.TICK_MS) { lastModeMs = now; observeMode(now) }
        }

        if (++sinceSample < DirectCaptureConfig.LEDGER_SAMPLE_CHUNKS) return true
        sinceSample = 0
        if (ledger.sample(framesRead, (time.nowMs() - loopStartMs) * 1_000_000L)) {
            routeLoss.noteNewLoss(android.os.SystemClock.elapsedRealtime())
            AppLogger.w(TAG, "Capture fell behind: ${ledger.lostMillis} ms of audio lost so far to ring overrun")
        }
        return true
    }

    /**
     * The record returned to audio after failed reads. A run shorter than the ring lost nothing and closes as recovered. A run of a ring or more
     * is filled, less the ring (it may have held the audio that arrives first), but only while the gate says a call is up; a run the gate would
     * not let us fill stays UNRECOVERED (the good read that follows closes it as lost) and says so in a keyed line.
     */
    private fun endRunOnSameRecord(now: Long) {
        // A port that reports no ring still gets the loop's tolerance floor, or every pause would be filled whole.
        val ringMs = maxOf(held.port.bufferSizeInFrames, DirectCaptureConfig.MIN_TOLERANCE_FRAMES) * 1000L / DirectCaptureConfig.SAMPLE_RATE
        val lostMs = now - lastGoodMs
        if (lostMs < ringMs) { tally.closeRunRecovered(now); return }
        // The stall is not a ring overrun as well: the ledger counts again from the next sample.
        ledger.rebaseline()
        val verdict = observeMode(now)
        if (verdict != LegacyModeGate.Verdict.OPEN) {
            recoveryLog.noteKeyed("direct short gap", "at=${lastGoodMs - loopStartMs} lostMs=$lostMs outcome=unfilled gate=${gate.why(verdict)}")
            return
        }
        val filledMs = lostMs - ringMs
        var frames = filledMs * DirectCaptureConfig.SAMPLE_RATE / 1000L
        if (driver != null) {
            // The partial slot is padded and pushed BEFORE the gap, so a gap never lands inside a slot; the padded frames are not owed twice.
            val end = driver.endRecord()
            offerComposed(end.parts)
            frames = (frames - end.padFrames).coerceAtLeast(0L)
        }
        addDead(frames)
        recoveryLog.noteKeyed("direct short gap", "at=${lastGoodMs - loopStartMs} lostMs=$lostMs filledMs=$filledMs same-record")
        tally.closeRunRecovered(now)
    }

    private fun onNoAudio(read: Int, now: Long): Boolean {
        // A stop (or the start of one) is never read as a death.
        if (stopped()) return false
        if (read < 0) errorStreak++ else errorStreak = 0
        if (read < 0 && errorStreak >= CaptureReopenPolicy.DEATH_ERROR_READS) {
            // The gate is asked BEFORE the record is let go: a mode this app may not reopen in leaves the old record where it is, still the one capture.
            if (mayDecide(now, "error")) return handleDeath(Deaths.ERROR, read, now, freeFirst = false)
        } else if (read == 0 && now - lastGoodMs >= CaptureReopenPolicy.ZERO_RUN_SUSPECT_MS && mayDecide(now, "zero-run")) {
            // One free look per run of audio; once spent, a zero run on a record that never gave audio is a budgeted death like any other.
            val free = !zeroReopenTried
            zeroReopenTried = true
            return handleDeath(Deaths.ZERO, read, now, freeFirst = free)
        }
        return !time.park(CaptureReopenPolicy.FAILED_READ_PARK_MS)
    }

    /**
     * Asks the gate whether a dead (or suspect) record may be decided about now. OPEN (a call is up) and, for an error death, NOT_YET and ENDED
     * mean yes: the flow releases the record and reopens or ends. A zero run needs OPEN: a ring is not a reason to reopen. An OTHER_MODE or
     * UNKNOWN answer means no: the record is KEPT and read with a short park (native restore may bring it back), once-per-reason keyed line, and the
     * gate is asked again after [HOLD_RECHECK_MS].
     */
    private fun mayDecide(now: Long, kind: String): Boolean {
        if (heldKey != null && now - heldCheckedMs < HOLD_RECHECK_MS) return false
        if (!modeWanted) { modeWanted = true; modeNeeded(true) }
        val verdict = observeMode(now)
        val yes = when (verdict) {
            LegacyModeGate.Verdict.OPEN -> true
            LegacyModeGate.Verdict.NOT_YET, LegacyModeGate.Verdict.ENDED -> kind == "error"
            LegacyModeGate.Verdict.OTHER_MODE, LegacyModeGate.Verdict.UNKNOWN -> false
        }
        if (yes) { heldKey = null; return true }
        heldCheckedMs = now
        val key = "$kind ${gate.why(verdict)}"
        if (key != heldKey) {
            heldKey = key
            recoveryLog.noteKeyed("direct hold", "kind=$kind gate=${gate.why(verdict)} outcome=kept at=${lastGoodMs - loopStartMs}")
        }
        return false
    }

    /** Releases the dead record, then reopens or probes until a record is back (true), the call ends or a stop comes (false). */
    private fun handleDeath(kind: Deaths, code: Int, now: Long, freeFirst: Boolean): Boolean {
        val t0 = lastGoodMs
        policy.died(t0)
        incidents++
        val incident = incidents
        val route = if (routeLoss.routeChanges > routeChangesAtSegment) "changed" else "same"
        keyedIncident("direct death#$incident", "code=$code(${CaptureFaultLines.codeName(code)}) at=${t0 - loopStartMs} route=$route kind=${if (kind == Deaths.ERROR) "error" else "zero"}")
        unlisten?.let { runCatching { it() } }
        unlisten = null
        // 2: the old record is ALWAYS gone before any open (never two voice captures). A stop that took it first means this is a stop.
        val mine = slot.take(held) ?: return false
        runCatching { dispose(mine) }.onFailure { AppLogger.w(TAG, "Dead record release failed: ${it.javaClass.simpleName}") }
        val span = DeadSpan(t0)
        if (driver != null) {
            val end = driver.endRecord()
            offerComposed(end.parts)
            span.owePad(end.padFrames)
        }
        return recover(incident, span, freeFirst)
    }

    private fun recover(incident: Int, span: DeadSpan, freeFirst: Boolean): Boolean {
        var free = freeFirst
        var attempts = 0
        while (true) {
            val probe = !free && policy.isProbeNext
            if (!wait(if (free) 0L else policy.nextWaitMs(), span)) return false
            // The attempt is pending until the call mode says a call is up; a closed gate is not an attempt and wakes nothing else.
            var noted: LegacyModeGate.Verdict? = null
            while (lastVerdict != LegacyModeGate.Verdict.OPEN) {
                if (lastVerdict == LegacyModeGate.Verdict.ENDED) { gateEnded(incident, attempts); return false }
                if (lastVerdict != noted) {
                    noted = lastVerdict // said once per change of reason, so a long wait costs one line, not one per second
                    keyedIncident("direct reopen#$incident", "attempts=$attempts/${CaptureReopenPolicy.BURST_ATTEMPTS} last=gate(${gate.why(lastVerdict)}) outcome=waiting deadMs=${span.coveredMs}")
                }
                if (time.park(CaptureReopenPolicy.TICK_MS)) return false
                tick(span)
            }
            if (stopped()) return false
            if (!free) policy.attemptMade()
            free = false
            attempts++
            when (attempt(incident, span, attempts, probe)) {
                Attempt.RECOVERED -> return true
                Attempt.EXIT -> return false
                Attempt.FAILED -> Unit
            }
        }
    }

    /** Waits [ms] in ticks of at most a second; each tick reads the mode and accrues the dead time. False when a stop released the wait. */
    private fun wait(ms: Long, span: DeadSpan): Boolean {
        if (ms <= 0L) { tick(span); return !stopped() }
        var remaining = ms
        while (remaining > 0L) {
            val slice = minOf(remaining, CaptureReopenPolicy.TICK_MS)
            if (time.park(slice)) return false
            remaining -= slice
            tick(span)
        }
        return true
    }

    private fun tick(span: DeadSpan) {
        val now = time.nowMs()
        lastVerdict = observeMode(now)
        when (lastVerdict) {
            LegacyModeGate.Verdict.ENDED -> Unit // the call ended here: the run stops growing, nothing more is filled
            LegacyModeGate.Verdict.OPEN -> { tally.noteNoAudio(now); accrue(span, now) }
            else -> tally.noteNoAudio(now) // the call may still be up: the unrecovered run goes on, nothing is filled until the mode says a call is up
        }
    }

    private fun accrue(span: DeadSpan, now: Long) {
        for (frames in span.take(now)) addDead(frames)
    }

    private fun addDead(frames: Long) {
        deadFrames += frames
        if (driver == null) queue.addGap(frames, CaptureChunkQueue.GapKind.DEAD) else offerComposed(driver.gap(frames))
    }

    private fun observeMode(now: Long): LegacyModeGate.Verdict {
        if (inCallEver()) gate.noteInCallSeen()
        val mode = runCatching { modeReader() }.getOrNull()
        lastVerdict = gate.observe(mode, now)
        return lastVerdict
    }

    /** One open, install, start. Whoever takes the record out of the slot releases it, exactly once. */
    private fun attempt(incident: Int, span: DeadSpan, attempts: Int, probe: Boolean): Attempt {
        val opened = runCatching { opener.open(firstChannels) }
            .onFailure { AppLogger.w(TAG, "Direct capture reopen: open threw ${it.javaClass.simpleName}") }.getOrNull()
        if (opened == null) return failed(incident, attempts, "open", span, probe)
        val fresh = Held(opened.port, CaptureAudit.opened("direct capture reopen (ch=${opened.channels})"), opened.channels)
        // Installed only while no stop has begun; a refused record is released by the slot, and start is never called on it.
        if (!slot.install(fresh) { !stopped() }) return Attempt.EXIT
        val started = runCatching { opener.start(opened.port) }.isSuccess
        if (!started) return failedAfterInstall(fresh, incident, attempts, "start", span, probe)
        if (!opened.port.isRecording) return failedAfterInstall(fresh, incident, attempts, "state", span, probe)
        recovered(fresh, incident, span, attempts, probe)
        return Attempt.RECOVERED
    }

    private fun failedAfterInstall(fresh: Held, incident: Int, attempts: Int, why: String, span: DeadSpan, probe: Boolean): Attempt {
        // Null: the stop won and released it (or will); this is not a failed attempt.
        val mine = slot.take(fresh) ?: return Attempt.EXIT
        runCatching { dispose(mine) }
        return failed(incident, attempts, why, span, probe)
    }

    private fun failed(incident: Int, attempts: Int, why: String, span: DeadSpan, probe: Boolean): Attempt {
        keyedIncident(
            "direct reopen#$incident",
            "attempts=$attempts/${CaptureReopenPolicy.BURST_ATTEMPTS} last=$why outcome=${if (policy.isProbeNext || probe) "probing" else "retrying"} deadMs=${span.coveredMs}",
        )
        return Attempt.FAILED
    }

    private fun gateEnded(incident: Int, attempts: Int) {
        keyedIncident("direct reopen#$incident", "attempts=$attempts/${CaptureReopenPolicy.BURST_ATTEMPTS} last=gate(${gate.why(LegacyModeGate.Verdict.ENDED)}) outcome=ended")
        // Nothing more to do for this session's call; parked until the stop, at no cost.
        while (!time.park(PARK_AFTER_END_MS)) { /* waiting for the stop */ }
    }

    private fun recovered(fresh: Held, incident: Int, span: DeadSpan, attempts: Int, probe: Boolean) {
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
        policy.segmentUnproven()
        segmentUnproven = true
        if (probe) probes++ else reopens++
        listen(fresh)
        keyedIncident("direct reopen#$incident", "attempts=$attempts/${CaptureReopenPolicy.BURST_ATTEMPTS} last=ok outcome=recovered deadMs=${span.coveredMs}$channelsNote")
    }

    /** The first shape is the encoder's: a record that came back with another channel count is converted, never pinned or stopped (#264). */
    private fun toFirstShape(read: Int): Pair<ByteArray, Int> {
        if (held.channels == firstChannels) return pcm to read
        val n = PcmChannelConverter.convert(pcm, read, held.channels, firstChannels, converted)
        return converted to n
    }

    private fun keyedIncident(key: String, outcome: String) {
        val n = key.substringAfter('#', "").toIntOrNull() ?: incidents
        if (n > MAX_KEYED_INCIDENTS) { if (key.startsWith("direct death")) incidentsNotKeyed++; return }
        recoveryLog.noteKeyed(key, outcome)
    }

    /** The composite's output into the queue: PCM in chunk-sized pieces; a lost span as a gap (BabApps #571, so it is written as silence and the meter sees a gap, never a run of zeros). */
    private fun offerComposed(parts: List<DrivenPart>) = Companion.offerComposed(queue, parts)

    companion object {
        private const val TAG = "CV:DirectCapture"

        /** After the call has ended the reader waits for the stop in steps this long. */
        private const val PARK_AFTER_END_MS = 10_000L

        /** Only the first incidents of a call are keyed in the recovery log (it has 8 slots); the rest are counted in the summary line. */
        private const val MAX_KEYED_INCIDENTS = 3

        /** A kept record's gate is asked again this often (the mode cache answers; nothing is read from the system here). */
        private const val HOLD_RECHECK_MS = 250L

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
                is DrivenPart.Swap -> {}
            }
        }
    }
}
