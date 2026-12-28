/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import android.media.MediaMuxer
import com.baba.callvault.data.LibraryWords
import com.baba.callvault.server.DebugFaults
import com.baba.callvault.transcription.ChunkPlan
import com.baba.callvault.transcription.TranscriptSegment
import com.baba.callvault.transcription.cloud.FormatRefusal.Reading
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import kotlin.coroutines.cancellation.CancellationException

/**
 * One recording's upload to a cloud service: whole where it fits, else in passes, and what each refusal means
 * (issue #48, R21, G10 §5). Built per recording by [CloudTranscriber]; the media work is behind [CloudAudio].
 *
 * Passes are sent one at a time and in order; [stop] (the run's own token) is read before every request, so nothing is
 * sent after a Stop.
 *
 * What a refusal means (G10 §5.2, r2 H8): only a POSITIVE reading ([Reading.FORMAT]) marks the service's container as
 * refused and sends WAV (11x the data). An ambiguous refusal ([Reading.NONE]: a bare 400, a timed-out body, a format word
 * next to a model word) is settled by two more readings: the whole upload goes to container passes (an "audio too long"
 * is answered there), and a NONE on container pass 1 gets ONE WAV pass 1. That WAV accepted means the container was
 * refused (mark, WAV for the rest); refused too means the audio was, said so honestly (REJECTED, no mark). Never more
 * than one WAV probe per recording, none over [wavProbeMaxBytes], and none again this session for a service whose probe
 * was refused ([WavProbeVerdicts]). A real failure (429, 5xx, network) stays a retry: it is thrown as it came.
 */
internal class CloudUploadRun(
    private val endpoint: CloudEndpoint,
    private val client: CloudTranscriptionClient,
    private val key: String,
    private val language: String?,
    private val audio: CloudAudio,
    private val refusals: ContainerRefusals,
    private val stop: () -> Boolean,
    private val onProgress: (Int) -> Unit,
    /** The always-on log (CallEndLog): sizes, statuses and our own token words only. */
    private val alwaysOn: (SafeLine) -> Unit,
    /** 📐 A 5 min 30 s WAV pass is ≈ 10.5 MB; over this the probe is not sent. */
    private val wavProbeMaxBytes: Long = UploadFormat.SINGLE_UPLOAD_MAX_BYTES,
    /** The run's finished passes (G10-C §4.4); null when none may be kept (a clip, or a key field unreadable). */
    private val checkpoints: CloudPassStore? = null,
    /** Told the pass about to be sent (1-based index, total), for the run token's `pass i/n` and the yield's pass boundary. */
    private val onPass: (Int, Int) -> Unit = { _, _ -> },
    /**
     * Whether a finished request may be kept now (G10-C r2): while the token is clear, or when it was interrupted by a Yield or
     * a SystemStop (a request in flight finishes into the call, L7, and its answer is complete, so it is not billed again),
     * never after a Delete or a user's Stop.
     */
    private val mayKeep: () -> Boolean = { !stop() },
) {

    /** True once this recording's one WAV probe was sent (r2 H8: never a second). */
    private var probed = false

    private val verdictKey = WavProbeVerdicts.keyOf(endpoint, language)

    /** Debug builds only (run E6): passes from this index on fail as a passing cloud failure, without being sent. */
    private val failFromPass: Int? = DebugFaults.current().takeIf { it.has(DebugFaults.Fault.TX_PASS_FAIL_AFTER) }
        ?.ms(DebugFaults.Fault.TX_PASS_FAIL_AFTER)?.toInt()

    fun run(): List<TranscriptSegment> {
        // A run interrupted while it waited sends nothing (and bills nothing).
        if (stop()) return emptyList()
        // A valid checkpoint with finished passes resumes at the next one, in the mode it recorded: no whole upload, no first
        // container pass and no WAV probe again (G10-C K4, G10-E L5). Otherwise the normal plan.
        resumed()?.let { return it }
        val mark = refusals.check(endpoint)
        try {
            return upload(mark)
        } catch (e: CloudError) {
            // A recheck that ended OTHER (the model, language, length or size refused, nothing said about the container)
            // keeps the old mark another day, so the next run does not re-probe at once (L4k). A passing failure leaves
            // RECHECK_DUE, so its retry probes again; so does a refusal of both formats, which the session cache answers
            // without another WAV (marking it would send WAV the service refuses on every run).
            if (mark == ContainerRefusals.Mark.RECHECK_DUE && e.containerReading == Reading.OTHER &&
                refusals.check(endpoint) == ContainerRefusals.Mark.RECHECK_DUE
            ) {
                refusals.markRefused(endpoint)
                alwaysOn(SafeLine.of(LibraryLines.CLOUD_CONTAINER_RECHECK_INCONCLUSIVE, Arg.status(e.httpStatus ?: 0)))
            }
            throw e
        }
    }

    private fun upload(mark: ContainerRefusals.Mark): List<TranscriptSegment> {
        when (mark) {
            ContainerRefusals.Mark.REFUSED -> {
                // This service refused the container less than a day ago (R21): straight to WAV, no container first.
                AppLogger.i(TAG, "${endpoint.label} refused the recording's container before; sending WAV passes")
                return wavPasses()
            }
            // A day after the mark the container is tried once again: success clears the mark, FORMAT sets it again.
            ContainerRefusals.Mark.RECHECK_DUE -> AppLogger.i(TAG, "${endpoint.label}: rechecking the container refused a day ago")
            ContainerRefusals.Mark.NOT_MARKED -> Unit
        }
        val probe = audio.probe
        if (UploadFormat.sendsWhole(probe.fileName, probe.sizeBytes, audio.length.ms)) {
            val format = requireNotNull(UploadFormat.forFileName(probe.fileName))
            // Sizes only — never words, never the key.
            AppLogger.i(TAG, "Sending the recording whole: ${probe.sizeBytes / BYTES_PER_KB} KB as ${format.contentType}")
            try {
                return client.transcribe(endpoint, key, audio.readAll(), format, language)
                    .also {
                        onProgress(PERCENT)
                        refusals.noteContainerWorked(endpoint)
                        keepWhole(it)
                    }
            } catch (e: CloudError) {
                // A 413 is a size complaint: container passes answer it. Any refusal that is not of the container (a
                // retired model name, a 404) would be refused again, so it is thrown without a second upload (R21).
                val reading = if (e.kind == CloudError.Kind.TOO_LARGE) Reading.NONE else e.containerReading ?: throw e
                when (reading) {
                    Reading.FORMAT -> {
                        containerLine(SafeLine.of(LibraryLines.CLOUD_OUTCOME_FORMAT), e)
                        refusals.markRefused(endpoint)
                        return wavPasses()
                    }
                    Reading.OTHER -> {
                        containerLine(SafeLine.of(LibraryLines.CLOUD_OUTCOME_OTHER), e)
                        throw e
                    }
                    Reading.NONE -> {
                        AppLogger.w(TAG, "${endpoint.label} refused the whole upload without naming the format (${e.httpStatus}); sending container passes")
                        return containerPasses(wholeNone = e)
                    }
                }
            }
        }
        return containerPasses(wholeNone = null)
    }

    // ── Container passes ────────────────────────────────────────────────────────────────────

    /** [wholeNone]: the whole upload's ambiguous refusal, when there was one (for the always-on line). */
    private fun containerPasses(wholeNone: CloudError?): List<TranscriptSegment> {
        val remuxAs = UploadFormat.forRemuxedCodec(audio.probe.trackMime) ?: return wavPasses()
        return if (audio.length.declared) seekableContainer(remuxAs, wholeNone) else sequentialContainer(remuxAs, wholeNone)
    }

    /** What to do after a container pass was refused. FORMAT, OTHER and NONE on a later pass end here (G10 §5.2). */
    private enum class AfterRefusal { WAV_FROM_HERE, PROBE_WAV_PASS_ONE }

    private fun afterRefusal(e: CloudError, index: Int): AfterRefusal {
        // Not a refusal of the container (429 after its retries, 5xx, network, 404, 413 on a pass): thrown as it came.
        val reading = e.containerReading ?: throw e
        return when (reading) {
            Reading.FORMAT -> {
                containerLine(SafeLine.of(LibraryLines.CLOUD_OUTCOME_FORMAT), e)
                refusals.markRefused(endpoint)
                AfterRefusal.WAV_FROM_HERE
            }
            Reading.OTHER -> {
                containerLine(SafeLine.of(LibraryLines.CLOUD_OUTCOME_OTHER), e)
                throw e
            }
            // Pass 1 is the first container request (after a NONE on the whole upload, or as the run's first request).
            Reading.NONE -> if (index == 0) {
                AfterRefusal.PROBE_WAV_PASS_ONE
            } else {
                // Earlier passes were accepted, so the container is not refused: REJECTED, no mark, no WAV.
                containerLine(SafeLine.of(LibraryLines.CLOUD_OUTCOME_NONE_REJECTED_AT, Arg.count(index + 1)), e)
                throw e
            }
        }
    }

    /** The first container pass was accepted: the container works here (clears an old mark). */
    private fun firstPassAccepted(wholeNone: CloudError?) {
        refusals.noteContainerWorked(endpoint)
        wholeNone?.let { containerLine(SafeLine.of(LibraryLines.CLOUD_OUTCOME_NONE_PASSES_OK), it) }
    }

    /** Passes of five minutes with a [CloudSeam.CLOUD_OVERLAP_MS] run-up, each remuxed (no decode); a resume starts at [from]. */
    private fun seekableContainer(
        remuxAs: UploadFormat.Named,
        wholeNone: CloudError?,
        from: Int = 0,
        passes: MutableList<CloudSeam.Pass> = mutableListOf(),
    ): List<TranscriptSegment> {
        val plan = cloudPlan()
        AppLogger.i(TAG, "Sending ${audio.length.seekableMs / MS_PER_SECOND}s in ${plan.size} pass(es), ${remuxAs.contentType}")
        for (index in from until plan.size) {
            if (stop()) break
            val sent = try {
                sendRemuxed(plan, index, remuxAs)
            } catch (e: CloudError) {
                return when (afterRefusal(e, index)) {
                    AfterRefusal.WAV_FROM_HERE -> seekableWav(plan, from = index, passes)
                    AfterRefusal.PROBE_WAV_PASS_ONE -> {
                        val first = probeSeekablePassOne(plan, e) ?: return join(passes)
                        passes += first
                        keep(CloudPassStore.WAV, passes) { plan[it].decodeFromMs }
                        seekableWav(plan, from = 1, passes)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The cut itself failed on the phone (a muxer error): nothing about the service, so no mark.
                cutFailed(Arg.cls(e))
                return seekableWav(plan, from = index, passes)
            }
            if (index == 0) firstPassAccepted(wholeNone)
            passes += sent
            keep(CloudPassStore.CONTAINER, passes) { plan[it].decodeFromMs }
            onProgress((index + 1) * PERCENT / plan.size)
        }
        return join(passes)
    }

    /** The one WAV probe on seekable pass 1; null when stopped first. */
    private fun probeSeekablePassOne(plan: List<ChunkPlan.Chunk>, refusal: CloudError): CloudSeam.Pass? {
        ensureProbeAllowed(refusal)
        if (stop()) return null
        val (startMs, samples) = audio.decodePass(plan, 0, stop)
        val chunk = plan[0].copy(decodeFromMs = startMs)
        if (stop()) return null
        if (samples.isEmpty()) return CloudSeam.Pass(chunk, emptyList())
        val segments = probeWav(refusal, samples, "Pass 1/${plan.size} (WAV probe)")
        onProgress(PERCENT / plan.size)
        return CloudSeam.Pass(chunk, shift(segments, startMs))
    }

    /** One seekable pass, packets copied, on the call's timeline. */
    private fun sendRemuxed(plan: List<ChunkPlan.Chunk>, index: Int, format: UploadFormat.Named): CloudSeam.Pass {
        onPass(index + 1, plan.size)
        val chunk = plan[index]
        val cut = audio.remuxPass(plan, index, muxerFormat(format)) ?: error("No audio track")
        if (cut.bytes.isEmpty()) return CloudSeam.Pass(chunk.copy(decodeFromMs = cut.startMs), emptyList())
        AppLogger.i(TAG, "Pass ${index + 1}/${plan.size}: uploading ${cut.bytes.size / BYTES_PER_KB} KB from ${cut.startMs} ms")
        val segments = send("Pass ${index + 1}/${plan.size}", index) { client.transcribe(endpoint, key, cut.bytes, format, language) }
        return CloudSeam.Pass(chunk.copy(decodeFromMs = cut.startMs), shift(segments, cut.startMs))
    }

    /**
     * A recording whose length is not declared, so it cannot be sought: cut into container pieces in one read
     * ([SequentialRemux]), all made before any is sent, then sent in order.
     */
    private fun sequentialContainer(
        remuxAs: UploadFormat.Named,
        wholeNone: CloudError?,
        resumedPasses: List<com.baba.callvault.transcription.PassCheckpoint.Pass> = emptyList(),
    ): List<TranscriptSegment> {
        val pieces = when (val outcome = audio.remuxSequential(muxerFormat(remuxAs), stop)) {
            is SequentialRemux.Outcome.Pieces -> outcome.pieces
            SequentialRemux.Outcome.Stopped -> return emptyList()
            is SequentialRemux.Outcome.Refused -> {
                // The cut failed on the phone, which says nothing about the service: no mark, and the decode still works.
                cutFailed(outcome.reason)
                return sequentialWav(mutableListOf(), from = 0)
            }
        }
        try {
            AppLogger.i(TAG, "Sending the recording (length not declared) in ${pieces.size} piece(s), ${remuxAs.contentType}")
            val passes = mutableListOf<CloudSeam.Pass>()
            for (piece in pieces) {
                if (stop()) break
                // A piece a checkpoint already holds (validated against the same plan) is not sent again.
                val done = resumedPasses.getOrNull(piece.index)
                if (done != null) {
                    passes += CloudSeam.Pass(piece.chunk, done.segments)
                    continue
                }
                onPass(piece.index + 1, pieces.size)
                val label = "Piece ${piece.index + 1}/${pieces.size}"
                val segments = try {
                    AppLogger.i(TAG, "$label: uploading ${piece.file.length() / BYTES_PER_KB} KB from ${piece.actualFromMs} ms")
                    send(label, piece.index) { client.transcribe(endpoint, key, piece.file.readBytes(), remuxAs, language) }
                } catch (e: CloudError) {
                    val next = afterRefusal(e, piece.index)
                    // The WAV fallback decodes the whole call: no container piece is kept on disk meanwhile (L2k).
                    UriCloudAudio.deletePieces(pieces)
                    return when (next) {
                        AfterRefusal.WAV_FROM_HERE -> sequentialWav(passes, from = piece.index)
                        // Only on piece 1, so nothing is covered yet: WAV window 1 is the probe.
                        AfterRefusal.PROBE_WAV_PASS_ONE -> sequentialWav(passes, from = 0, probeFor = e)
                    }
                }
                if (piece.index == 0) firstPassAccepted(wholeNone)
                passes += CloudSeam.Pass(piece.chunk, shift(segments, piece.actualFromMs))
                keep(CloudPassStore.CONTAINER, passes) { pieces[it].plannedFromMs }
                onProgress((piece.index + 1) * PERCENT / pieces.size)
            }
            return join(passes)
        } finally {
            UriCloudAudio.deletePieces(pieces)
        }
    }

    // ── WAV passes (the rescue for a refused container, or a codec that cannot be remuxed) ──

    private fun wavPasses(): List<TranscriptSegment> =
        if (audio.length.declared) seekableWav(cloudPlan(), from = 0, mutableListOf())
        else sequentialWav(mutableListOf(), from = 0)

    /** Seekable passes [from] on, each decoded to WAV, after the container [passes] already sent. */
    private fun seekableWav(plan: List<ChunkPlan.Chunk>, from: Int, passes: MutableList<CloudSeam.Pass>): List<TranscriptSegment> {
        if (from == 0) AppLogger.i(TAG, "Sending ${audio.length.seekableMs / MS_PER_SECOND}s in ${plan.size} pass(es), audio/wav")
        for (index in from until plan.size) {
            if (stop()) break
            passes += sendDecoded(plan, index)
            keep(CloudPassStore.WAV, passes) { plan[it].decodeFromMs }
            onProgress((index + 1) * PERCENT / plan.size)
        }
        return join(passes)
    }

    private fun sendDecoded(plan: List<ChunkPlan.Chunk>, index: Int): CloudSeam.Pass {
        onPass(index + 1, plan.size)
        val (startMs, samples) = audio.decodePass(plan, index, stop)
        val chunk = plan[index].copy(decodeFromMs = startMs)
        if (samples.isEmpty()) return CloudSeam.Pass(chunk, emptyList())
        val wav = WavEncoder.encode(samples)
        AppLogger.i(TAG, "Pass ${index + 1}/${plan.size}: uploading ${wav.size / BYTES_PER_KB} KB of WAV")
        val segments = send("Pass ${index + 1}/${plan.size}", index) { client.transcribe(endpoint, key, wav, language) }
        return CloudSeam.Pass(chunk, shift(segments, startMs))
    }

    /**
     * The recording decoded once, front to back, and sent as WAV windows (C122). Windows whose audio the container
     * [passes] already holds (indices below [from]: container pieces sit on the same grid, G10-C r2) are decoded but not sent. With [probeFor], the first window
     * sent is the one WAV probe for that container refusal.
     */
    private fun sequentialWav(
        passes: MutableList<CloudSeam.Pass>,
        from: Int,
        probeFor: CloudError? = null,
    ): List<TranscriptSegment> {
        probeFor?.let(::ensureProbeAllowed)
        AppLogger.i(TAG, "Sending ${audio.length.ms / MS_PER_SECOND}s (length not declared) in sequential passes, audio/wav")
        val estimated = ChunkPlan.plan(audio.length.ms, overlapMs = CloudSeam.CLOUD_OVERLAP_MS).size.coerceAtLeast(1)
        audio.decodeSequential(stop) { window ->
            if (stop() || window.index < from) return@decodeSequential
            if (window.audio.isEmpty()) {
                // Kept as an empty pass, so pass k stays at index k for the checkpoint.
                passes += CloudSeam.Pass(window.chunk, emptyList())
                return@decodeSequential
            }
            val label = "Pass ${window.index + 1}"
            val segments = if (probeFor != null && !probed) {
                probeWav(probeFor, window.audio, "$label (WAV probe)")
            } else {
                val wav = WavEncoder.encode(window.audio)
                AppLogger.i(TAG, "$label: uploading ${wav.size / BYTES_PER_KB} KB of WAV")
                send(label, window.index) { client.transcribe(endpoint, key, wav, language) }
            }
            passes += CloudSeam.Pass(window.chunk, shift(segments, window.chunk.decodeFromMs))
            keep(CloudPassStore.WAV, passes) { ChunkPlan.plannedFromMs(it, CloudSeam.CLOUD_OVERLAP_MS) }
            onProgress(((window.index + 1) * PERCENT / maxOf(estimated, window.index + 2)).coerceAtMost(PERCENT - 1))
        }
        return join(passes)
    }

    // ── Shared ──────────────────────────────────────────────────────────────────────────────

    // ── The WAV probe (G10 §5.2, r2 H8, r3 L1) ──────────────────────────────────────────────

    /** Before anything is decoded: at most one probe per recording, and none again this session after a refused one. */
    private fun ensureProbeAllowed(refusal: CloudError) {
        if (probed) throw refusal
        if (WavProbeVerdicts.isRefused(verdictKey)) {
            containerLine(SafeLine.of(LibraryLines.CLOUD_OUTCOME_WAV_PROBE_SESSION), refusal)
            throw CloudError.refusedBothFormats(endpoint.label, refusal.httpStatus)
        }
    }

    /** Sends [samples] as the one WAV pass 1 after an ambiguous container refusal, and settles what it meant. */
    private fun probeWav(refusal: CloudError, samples: FloatArray, label: String): List<TranscriptSegment> {
        val wavBytes = WavEncoder.HEADER_BYTES + samples.size.toLong() * WAV_BYTES_PER_SAMPLE
        if (wavBytes > wavProbeMaxBytes) {
            containerLine(SafeLine.of(LibraryLines.CLOUD_OUTCOME_WAV_PROBE_TOO_LARGE), refusal)
            throw CloudError.refusedNoWavTried(endpoint.label, refusal.httpStatus)
        }
        probed = true
        val wav = WavEncoder.encode(samples)
        AppLogger.i(TAG, "$label: uploading ${wav.size / BYTES_PER_KB} KB of WAV")
        val segments = try {
            send(label, 0) { client.transcribe(endpoint, key, wav, language) }
        } catch (e: CloudError) {
            // A real failure (busy, network) stays a retry. A refusal naming the model, language, length or size is that
            // problem, not the audio's (G10E-R1-G-L7): passed through as it came, and not remembered. Only FORMAT or NONE
            // on WAV too means the audio itself was refused.
            if (e.containerReading == null || e.containerReading == Reading.OTHER) throw e
            WavProbeVerdicts.noteRefused(verdictKey)
            containerLine(SafeLine.of(LibraryLines.CLOUD_OUTCOME_WAV_PROBE_REJECTED), refusal)
            throw CloudError.refusedBothFormats(endpoint.label, e.httpStatus)
        }
        // WAV was taken where the container was not: the container is what the service refused.
        refusals.markRefused(endpoint)
        containerLine(SafeLine.of(LibraryLines.CLOUD_OUTCOME_WAV_PROBE_OK), refusal)
        return segments
    }

    // ── Shared ──────────────────────────────────────────────────────────────────────────────

    /** One request for pass [index], retried in place while the service is busy (C168). */
    private fun send(label: String, index: Int, request: () -> List<TranscriptSegment>): List<TranscriptSegment> =
        PassRetry.run(label, stop) {
            val failFrom = failFromPass
            if (failFrom != null && index >= failFrom) {
                throw CloudError(CloudError.Kind.RETRY_LATER, "Debug fault: pass ${index + 1} failed on purpose.", DEBUG_FAULT_STATUS)
                    .withRetryAfter(0L) // no wait between PassRetry's tries: the run gives up at once
            }
            request()
        }

    /** A cut on the phone failed, so WAV goes instead (≈ 11x the data): told in the always-on log (G10E-R1-G-L1). */
    private fun cutFailed(reason: Arg) {
        AppLogger.w(TAG, "Could not cut the recording for upload (${reason.render()}); sending WAV passes")
        alwaysOn(SafeLine.of(LibraryLines.CLOUD_CONTAINER_CUT_FAILED, reason))
    }

    /** The always-on `cloud container:` line (App. C): statuses, sizes and our own token word, never the body or a name. */
    private fun containerLine(outcome: SafeLine, refusal: CloudError) {
        alwaysOn(
            SafeLine.of(
                LibraryLines.CLOUD_CONTAINER_LINE, Arg.line(outcome), Arg.status(refusal.httpStatus ?: 0),
                Arg.bytes(refusal.bodyBytes.toLong()), LibraryWords.refusalToken(refusal.refusal.token),
            ),
        )
    }

    // ── Checkpoints (G10-C §4.4) ────────────────────────────────────────────────────────────

    /**
     * Writes the passes [passes] holds beyond what the [mode]'s checkpoint has (so a switch to WAV at pass k carries passes
     * 0..k−1 into the WAV checkpoint too). Only after the upload returned, and only while [mayKeep].
     */
    private fun keep(mode: String, passes: List<CloudSeam.Pass>, plannedFromMs: (Int) -> Long) {
        val session = checkpoints?.session(mode) ?: return
        if (!mayKeep()) return
        for (index in session.passes.size until passes.size) {
            val pass = passes[index]
            session.write(com.baba.callvault.transcription.PassCheckpoint.Pass(index, plannedFromMs(index), pass.chunk.decodeFromMs, pass.segments))
        }
    }

    /** A whole upload that came back is kept as one pass of its own mode (r1 general M2), so a resume sends nothing. */
    private fun keepWhole(segments: List<TranscriptSegment>) {
        val session = checkpoints?.session(CloudPassStore.WHOLE) ?: return
        if (!mayKeep() || session.passes.isNotEmpty()) return
        session.write(com.baba.callvault.transcription.PassCheckpoint.Pass(0, 0L, 0L, segments))
    }

    /** The whole file as a one-pass plan: its length, or no upper bound when the length is unknown. */
    private fun wholePlan() = com.baba.callvault.transcription.PassCheckpoint.Plan.Seekable(
        listOf(ChunkPlan.Chunk(0L, 0L, audio.length.ms.takeIf { it > 0L } ?: (Long.MAX_VALUE / 4))),
    )

    /** The resume (K4): the mode whose valid checkpoint holds the most finished passes, or null for the normal plan. */
    private fun resumed(): List<TranscriptSegment>? {
        val store = checkpoints ?: return null
        // A whole upload that finished: nothing is sent again.
        store.session(CloudPassStore.WHOLE)?.load(wholePlan(), cloud = true)?.singleOrNull()?.let { whole ->
            alwaysOn(SafeLine.of(LibraryLines.CLOUD_RESUME_WHOLE, LibraryWords.passMode(CloudPassStore.WHOLE)))
            return whole.segments
        }
        val declared = audio.length.declared
        val plan = if (declared) com.baba.callvault.transcription.PassCheckpoint.Plan.Seekable(cloudPlan())
        else com.baba.callvault.transcription.PassCheckpoint.Plan.Sequential(ChunkPlan.TARGET_CHUNK_MS, CloudSeam.CLOUD_OVERLAP_MS)
        // Every walk is on the ChunkPlan grid (G10-C r2), so each mode is checkpointed for either length.
        val modes = listOf(CloudPassStore.CONTAINER, CloudPassStore.WAV)
        val (mode, done) = modes.mapNotNull { m -> store.session(m)?.load(plan, cloud = true)?.takeIf { it.isNotEmpty() }?.let { m to it } }
            .maxByOrNull { it.second.size } ?: return null
        val remuxAs = UploadFormat.forRemuxedCodec(audio.probe.trackMime)
        if (mode == CloudPassStore.CONTAINER && remuxAs == null) return null
        alwaysOn(SafeLine.of(LibraryLines.CLOUD_RESUME_PASSES, Arg.count(done.size), LibraryWords.passMode(mode)))
        AppLogger.i(TAG, "${endpoint.label}: resuming at pass ${done.size + 1} from a checkpoint ($mode)")
        if (!declared && mode == CloudPassStore.CONTAINER) return sequentialContainer(requireNotNull(remuxAs), wholeNone = null, resumedPasses = done)
        if (!declared) {
            val p = ChunkPlan.TARGET_CHUNK_MS
            val kept = done.mapTo(mutableListOf()) {
                CloudSeam.Pass(ChunkPlan.Chunk(it.actualFromMs, if (it.index == 0) 0L else it.index * p, (it.index + 1) * p), it.segments)
            }
            return sequentialWav(kept, from = done.size)
        }
        val chunks = cloudPlan()
        val passes = done.mapTo(mutableListOf()) { CloudSeam.Pass(chunks[it.index].copy(decodeFromMs = it.actualFromMs), it.segments) }
        if (passes.size >= chunks.size) return join(passes)
        return if (mode == CloudPassStore.CONTAINER) seekableContainer(requireNotNull(remuxAs), wholeNone = null, from = passes.size, passes = passes)
        else seekableWav(chunks, from = passes.size, passes)
    }

    private fun cloudPlan(): List<ChunkPlan.Chunk> = ChunkPlan.plan(audio.length.seekableMs, overlapMs = CloudSeam.CLOUD_OVERLAP_MS)

    /** Joins the passes; a run of more than one says how many seams met at a shared pause (§5.3). */
    private fun join(passes: List<CloudSeam.Pass>): List<TranscriptSegment> {
        val joined = CloudSeam.joinCounted(passes)
        if (passes.size > 1) {
            if (joined.agreed < joined.total) AppLogger.i(TAG, "seam: midpoint fallback (${joined.total - joined.agreed} of ${joined.total})")
            alwaysOn(SafeLine.of(LibraryLines.CLOUD_PASSES, Arg.count(passes.size), Arg.count(joined.agreed), Arg.count(joined.total)))
        }
        return joined.segments
    }

    private fun muxerFormat(format: UploadFormat.Named): Int =
        if (format.contentType == "audio/ogg") MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4

    private fun shift(segments: List<TranscriptSegment>, byMs: Long) =
        segments.map { segment ->
            segment.copy(
                startMs = segment.startMs + byMs,
                endMs = segment.endMs + byMs,
                parts = segment.parts.map { it.copy(startMs = it.startMs + byMs, endMs = it.endMs + byMs) },
            )
        }

    private companion object {
        const val TAG = "CV:CloudTranscribe"
        const val MS_PER_SECOND = 1000L
        const val BYTES_PER_KB = 1024
        const val PERCENT = 100
        const val WAV_BYTES_PER_SAMPLE = 2L
        const val DEBUG_FAULT_STATUS = 503
    }
}
