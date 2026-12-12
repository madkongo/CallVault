/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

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
}

/**
 * Empties the `AudioRecord` ring and does nothing else (issue #28b), moved out of the session behind [CapturePort] so a script can drive it.
 *
 * **This loop must never wait.** The ring holds ~80 ms; anything it waits for is audio Android discards silently. So a chunk is read,
 * handed to [queue], and the loop comes straight back. All the work that can stall (speaker detection, downmix, encode, mux, file
 * write) happens on the encoder thread behind the queue. Losses that happen anyway are counted: [RingOverrunLedger] compares frames the
 * hardware produced against frames read.
 *
 * [opener], [modeReader] and [time] are the seams the reopen and the fill use (BabApps #569, #571).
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
    private val setPriority: () -> Unit = {},
) {

    fun run() {
        val held = slot.current ?: return
        setPriority()
        val port = held.port
        val captureChannels = held.channels
        val pcm = ByteArray(DirectCaptureConfig.READ_CHUNK_BYTES)
        val captureBytesPerFrame = 2 * captureChannels
        // We always trail the hardware by up to the ring's own occupancy; only a deficit LARGER than the
        // ring means frames fell out of it. The floor keeps an unusually small ring from crying wolf.
        val ringFrames = port.bufferSizeInFrames
        val ledger = RingOverrunLedger(DirectCaptureConfig.SAMPLE_RATE, maxOf(ringFrames, DirectCaptureConfig.MIN_TOLERANCE_FRAMES))
        val startNanos = System.nanoTime()
        // #422, measure first: each routing change is set beside each new loss. Registration failing changes nothing about the capture.
        val routeLoss = RouteLossTally()
        val unlisten = port.onRoutingChanged { routeLoss.noteRouteChange(android.os.SystemClock.elapsedRealtime()) }
        var framesRead = 0L
        var chunksRead = 0L
        var sinceSample = 0
        // Counts failed reads and says the first; it never waits and never ends the loop, so the capture behaves as before.
        val faults = ReadFaultTally()

        try {
            while (!stopped()) {
                val read = port.read(pcm, pcm.size)
                if (faults.onRead(read)) {
                    AppLogger.w(TAG, "Direct capture read failed: $read (${CaptureFaultLines.codeName(read)}); further failures are counted, not logged")
                }
                if (read <= 0) continue
                framesRead += read / captureBytesPerFrame
                if (driver == null) {
                    queue.offer(pcm, read) // counted inside; never blocks
                } else {
                    if (chunksRead++ % DirectCaptureConfig.COMPOSITE_STAMP_EVERY == 0L) driver.refreshClock(runCatching { port.timestamp() }.getOrNull())
                    offerComposed(driver.push(pcm, read))
                }

                if (++sinceSample < DirectCaptureConfig.LEDGER_SAMPLE_CHUNKS) continue
                sinceSample = 0
                if (ledger.sample(framesRead, System.nanoTime() - startNanos)) {
                    routeLoss.noteNewLoss(android.os.SystemClock.elapsedRealtime())
                    AppLogger.w(TAG, "Capture fell behind: ${ledger.lostMillis} ms of audio lost so far to ring overrun")
                }
            }
        } finally {
            unlisten?.let { runCatching { it() } }
            faults.summary()?.let { host.readFaults(it) }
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

    /** The composite's output into the queue: PCM in chunk-sized pieces; a lost span as zeros (the timeline stays whole); a far change needs nothing here (the zeros of its gap are already in the PCM). */
    internal fun offerComposed(parts: List<DrivenPart>) = DirectReadLoop.offerComposed(queue, parts)

    companion object {
        private const val TAG = "CV:DirectCapture"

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
                is DrivenPart.Gap -> {
                    var left = part.frames * 4
                    while (left > 0) { val n = minOf(left, chunk.toLong()).toInt(); queue.offer(ByteArray(n), n); left -= n }
                }
                is DrivenPart.Swap -> {}
            }
        }
    }
}
