/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import android.content.Context
import android.media.MediaMuxer
import android.net.Uri
import com.baba.callvault.server.speakers.OfflineSpeakerLabeller
import com.baba.callvault.transcription.AudioDecoder
import com.baba.callvault.transcription.ChunkDecode
import com.baba.callvault.transcription.ChunkPlan
import com.baba.callvault.transcription.RunToken
import com.baba.callvault.transcription.TranscriptSegment
import com.baba.callvault.transcription.Transcriber
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * Transcribes a recording with a cloud service (issue #48).
 *
 * The recording goes up as it is — its own Ogg/Opus or M4A bytes, in ONE request when it is under
 * [UploadFormat.SINGLE_UPLOAD_MAX_BYTES] and no longer than [UploadFormat.SINGLE_UPLOAD_MAX_DURATION_MS]
 * (a longer call outlasts the 120 s wait for the answer). Longer or larger files, or containers the services do not take, are cut into passes (remuxed,
 * not re-encoded, where possible; WAV otherwise) and joined by [CloudSeam]. Decoding for upload used to
 * cost ~20 s per five-minute pass on the OP9, ten times the network round trip.
 *
 * A stereo recording is still decoded on the phone, alongside the upload, because the speaker labeller
 * reads who spoke from its raw channels; a mono one is not decoded at all.
 *
 * None of whisper.cpp's local repairs apply — no VAD, no SpeechGapSnap, no wrong-script retry — those
 * fix artefacts of the on-device decoder, and the runner skips them for a cloud engine id.
 *
 * Stop reaches it through the run's own [RunToken], read between and around passes (G10 §2.0).
 */
class CloudTranscriber(
    private val endpoint: CloudEndpoint,
    private val apiKey: String?,
    private val client: CloudTranscriptionClient = CloudTranscriptionClient(),
) {

    /** As a [Transcriber] for the runner. `modelPath`, `prompt` and `settings` are on-device only. */
    fun asTranscriber(): Transcriber = Transcriber { context, uri, _, language, _, speakers, _ ->
        transcribe(context, uri, language, speakers)
    }

    suspend fun transcribe(
        context: Context,
        uri: Uri,
        language: String?,
        speakers: OfflineSpeakerLabeller?,
    ): List<TranscriptSegment> = withContext(Dispatchers.IO) {
        // This run's own token (G10 §2.0): a Stop of another run can never reach it, and none of its own is ever cleared.
        // Read between and around passes; a cloud run holds no native flag and never takes the heavy-model permit.
        val token = RunToken.required()
        val stop: () -> Boolean = { token.isInterrupted }
        // Before anything else: with no key there is nothing to send, and saying so is the answer.
        val key = apiKey?.takeIf { it.isNotBlank() } ?: throw CloudError.notSetUp(endpoint.label)
        // How long it is (the whole-upload check) and whether it can be cut into seekable passes are different
        // questions (C122): a length worked out by scanning answers the first, only a declared one the second.
        val length = runCatching { AudioDecoder.length(context, uri) }.getOrDefault(AudioDecoder.Length.UNKNOWN)
        val probe = CloudAudioSource.probe(context, uri)
        progressPercent = 0
        try {
            coroutineScope {
                // Who spoke is read from the raw channels of a local decode. A mono file has none to
                // read, so it is not decoded at all; a stereo one is decoded alongside the upload, so
                // its cost hides behind the network instead of adding to it.
                val labelling = if (speakers != null && probe.channels >= 2) {
                    async { decodeForSpeakers(stop, context, uri, length, speakers) }
                } else null
                val segments = upload(stop, context, uri, key, language, length, probe)
                labelling?.await()
                AppLogger.i(TAG, "Produced ${segments.size} segments")
                segments
            }
        } finally {
            progressPercent = 0
        }
    }

    /** The whole recording in one request where it fits, else in passes. */
    private fun upload(
        stop: () -> Boolean, context: Context,
        uri: Uri,
        key: String,
        language: String?,
        length: AudioDecoder.Length,
        probe: CloudAudioSource.Probe,
    ): List<TranscriptSegment> {
        // A run interrupted while it waited sends nothing (and bills nothing).
        if (stop()) return emptyList()
        val refusals = refusalsOf(context)
        if (refusals.check(endpoint) == ContainerRefusals.Mark.REFUSED) {
            // This service already refused the container once (R21): straight to WAV, no whole upload first.
            AppLogger.i(TAG, "${endpoint.label} refused the recording's container before; sending WAV passes")
            return passes(stop, context, uri, key, language, length, remuxAs = null)
        }
        if (UploadFormat.sendsWhole(probe.fileName, probe.sizeBytes, length.ms)) {
            val format = requireNotNull(UploadFormat.forFileName(probe.fileName))
            // Sizes only — never words, never the key.
            AppLogger.i(TAG, "Sending the recording whole: ${probe.sizeBytes / BYTES_PER_KB} KB as ${format.contentType}")
            try {
                return client.transcribe(endpoint, key, CloudAudioSource.readAll(context, uri), format, language)
                    .also { progressPercent = PERCENT; refusals.noteContainerWorked(endpoint) }
            } catch (e: CloudError) {
                // Only a refused container (400/415) or size (413) gets WAV passes. Any other refusal, such as a
                // retired model name, would be refused again, so it is thrown without a second upload (R21).
                if (!e.isFormatRefusal && e.kind != CloudError.Kind.TOO_LARGE) throw e
                if (e.isFormatRefusal) refusals.markRefused(endpoint)
                AppLogger.w(TAG, "${endpoint.label} refused the recording as it is (${e.httpStatus}); sending WAV passes")
                return passes(stop, context, uri, key, language, length, remuxAs = null)
            }
        }
        return passes(stop, context, uri, key, language, length, remuxAs = UploadFormat.forRemuxedCodec(probe.trackMime))
    }

    /** Seekable passes when the container declares its length; otherwise one walk through the file (C122). */
    private fun passes(
        stop: () -> Boolean, context: Context, uri: Uri, key: String, language: String?,
        length: AudioDecoder.Length, remuxAs: UploadFormat.Named?,
    ): List<TranscriptSegment> =
        if (length.declared) inPasses(stop, context, uri, key, language, length.seekableMs, remuxAs)
        else inSequentialPasses(stop, context, uri, key, language, length)

    /**
     * Passes for a recording that cannot be sought: decoded once, front to back, and sent as WAV (a remux cuts by
     * seeking). The seam rules are the same as for seekable passes.
     */
    private fun inSequentialPasses(
        stop: () -> Boolean, context: Context, uri: Uri, key: String, language: String?, length: AudioDecoder.Length,
    ): List<TranscriptSegment> {
        AppLogger.i(TAG, "Sending ${length.ms / MS_PER_SECOND}s (length not declared) in sequential passes, audio/wav")
        val passes = mutableListOf<CloudSeam.Pass>()
        val estimated = ChunkPlan.plan(length.ms, overlapMs = CloudSeam.CLOUD_OVERLAP_MS).size.coerceAtLeast(1)
        AudioDecoder.decodeWindows(
            context, uri,
            shouldStop = { stop() },
            overlapMs = CloudSeam.CLOUD_OVERLAP_MS,
        ) { window ->
            if (stop() || window.audio.isEmpty()) return@decodeWindows
            val label = "Pass ${window.index + 1}"
            val wav = WavEncoder.encode(window.audio)
            AppLogger.i(TAG, "$label: uploading ${wav.size / BYTES_PER_KB} KB of WAV")
            val segments = PassRetry.run(label, { stop() }) {
                client.transcribe(endpoint, key, wav, language)
            }
            passes += CloudSeam.Pass(window.chunk, shift(segments, window.chunk.decodeFromMs))
            progressPercent = ((window.index + 1) * PERCENT / maxOf(estimated, window.index + 2)).coerceAtMost(PERCENT - 1)
        }
        return CloudSeam.join(passes)
    }

    private fun refusalsOf(context: Context) =
        ContainerRefusals(context.getSharedPreferences(ContainerRefusals.PREFS_NAME, Context.MODE_PRIVATE))

    /**
     * Passes of five minutes with a [CloudSeam.CLOUD_OVERLAP_MS] run-up, joined by [CloudSeam]. Each is
     * remuxed into [remuxAs] when given — no decode — and decoded to WAV otherwise or when refused.
     */
    private fun inPasses(
        stop: () -> Boolean, context: Context,
        uri: Uri,
        key: String,
        language: String?,
        durationMs: Long,
        remuxAs: UploadFormat.Named?,
    ): List<TranscriptSegment> {
        val plan = ChunkPlan.plan(durationMs, overlapMs = CloudSeam.CLOUD_OVERLAP_MS)
        AppLogger.i(TAG, "Sending ${durationMs / MS_PER_SECOND}s in ${plan.size} pass(es), ${remuxAs?.contentType ?: "audio/wav"}")
        val passes = mutableListOf<CloudSeam.Pass>()
        var remux = remuxAs
        for (index in plan.indices) {
            if (stop()) break
            val chunk = plan[index]
            val sent = remux?.let { format ->
                runCatching { sendRemuxed(stop, context, uri, key, language, plan, index, format) }
                    .onSuccess { refusalsOf(context).noteContainerWorked(endpoint) }
                    .onFailure {
                        // Only a refused container falls back to WAV; any other cloud error is thrown (R21).
                        if (it is CloudError && !it.isFormatRefusal) throw it
                        if (it is CloudError) refusalsOf(context).markRefused(endpoint)
                        AppLogger.w(TAG, "Pass ${index + 1}: remuxed upload failed (${it.javaClass.simpleName}); using WAV")
                        remux = null
                    }.getOrNull()
            } ?: sendDecoded(stop, context, uri, key, language, plan, index)
            passes += CloudSeam.Pass(chunk.copy(decodeFromMs = sent.first), sent.second)
            progressPercent = (index + 1) * PERCENT / plan.size
        }
        return CloudSeam.join(passes)
    }

    /** One pass, packets copied: (where it really starts, its segments on the call's timeline). */
    private fun sendRemuxed(
        stop: () -> Boolean, context: Context, uri: Uri, key: String, language: String?,
        plan: List<ChunkPlan.Chunk>, index: Int, format: UploadFormat.Named,
    ): Pair<Long, List<TranscriptSegment>> {
        val chunk = plan[index]
        val outputFormat = if (format.contentType == "audio/ogg") MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG
            else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        val toMs = if (plan.size == 1 || chunk.endMs <= 0L) Long.MAX_VALUE else chunk.endMs
        val cut = CloudAudioSource.remux(context, uri, chunk.decodeFromMs, toMs, outputFormat, context.cacheDir)
            ?: error("No audio track")
        if (cut.bytes.isEmpty()) return cut.startMs to emptyList()
        AppLogger.i(TAG, "Pass ${index + 1}/${plan.size}: uploading ${cut.bytes.size / BYTES_PER_KB} KB from ${cut.startMs} ms")
        val segments = PassRetry.run("Pass ${index + 1}/${plan.size}", { stop() }) {
            client.transcribe(endpoint, key, cut.bytes, format, language)
        }
        return cut.startMs to shift(segments, cut.startMs)
    }

    /** One pass decoded to WAV — the fallback for containers that cannot be remuxed or were refused. */
    private fun sendDecoded(
        stop: () -> Boolean, context: Context, uri: Uri, key: String, language: String?,
        plan: List<ChunkPlan.Chunk>, index: Int,
    ): Pair<Long, List<TranscriptSegment>> {
        val slice = ChunkDecode.decode(context, uri, plan, index, speakers = null) { stop() }
        if (slice.audio.isEmpty()) return slice.startMs to emptyList()
        val wav = WavEncoder.encode(slice.audio)
        AppLogger.i(TAG, "Pass ${index + 1}/${plan.size}: uploading ${wav.size / BYTES_PER_KB} KB of WAV")
        val segments = PassRetry.run("Pass ${index + 1}/${plan.size}", { stop() }) {
            client.transcribe(endpoint, key, wav, language)
        }
        return slice.startMs to shift(segments, slice.startMs)
    }

    /** Decodes the recording only to hand its channels to the speaker labeller; the audio is dropped. */
    private fun decodeForSpeakers(stop: () -> Boolean, context: Context, uri: Uri, length: AudioDecoder.Length, speakers: OfflineSpeakerLabeller) {
        if (!length.declared) {
            AudioDecoder.decodeWindows(
                context, uri,
                onInterleaved = { pcm, len, channels, rate, startMs ->
                    runCatching { speakers.accept(pcm, len, channels, rate, startMs) }
                        .onFailure { AppLogger.w(TAG, "speaker labelling skipped this pass: ${it.message}") }
                },
                shouldStop = { stop() },
            ) { }
            return
        }
        val plan = ChunkPlan.plan(length.seekableMs)
        for (index in plan.indices) {
            if (stop()) return
            ChunkDecode.decode(context, uri, plan, index, speakers) { stop() }
        }
    }

    private fun shift(segments: List<TranscriptSegment>, byMs: Long) =
        segments.map { it.copy(startMs = it.startMs + byMs, endMs = it.endMs + byMs) }

    companion object {
        private const val TAG = "CV:CloudTranscribe"
        private const val MS_PER_SECOND = 1000L
        private const val BYTES_PER_KB = 1024
        private const val PERCENT = 100

        /** How far through the current recording, by finished passes; 0 when idle. Read by the worker. */
        @Volatile
        var progressPercent: Int = 0
            private set
    }
}
