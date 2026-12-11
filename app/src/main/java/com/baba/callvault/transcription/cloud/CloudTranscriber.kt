/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import android.content.Context
import android.net.Uri
import com.baba.callvault.server.speakers.OfflineSpeakerLabeller
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.transcription.AudioDecoder
import com.baba.callvault.transcription.ChunkDecode
import com.baba.callvault.transcription.ChunkPlan
import com.baba.callvault.transcription.PassCheckpoint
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
 * (a longer call outlasts the 120 s wait for the answer). Longer or larger files, or containers the services do not take,
 * are cut into passes (remuxed, not re-encoded, where possible; WAV otherwise) and joined by [CloudSeam]: see
 * [CloudUploadRun]. Decoding for upload used to cost ~20 s per five-minute pass on the OP9, ten times the network round trip.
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
                val run = CloudUploadRun(
                    endpoint, client, key, language,
                    audio = UriCloudAudio(context, uri, length, probe),
                    refusals = refusalsOf(context),
                    stop = stop,
                    onProgress = { progressPercent = it },
                    alwaysOn = { line -> CallEndLog.record(context, line) },
                    checkpoints = checkpointsFor(context, token, uri, language, length),
                    mayKeep = { mayKeep(token.interrupt) },
                    onPass = { index, total ->
                        token.passIndex = index
                        token.passCount = total
                    },
                )
                val segments = run.run()
                labelling?.await()
                AppLogger.i(TAG, "Produced ${segments.size} segments")
                segments
            }
        } finally {
            progressPercent = 0
        }
    }

    /**
     * The run's pass checkpoints (G10-C §4.4), one per upload mode; null for a clip (never resumed) or when the recording's
     * size or mtime cannot be read (no checkpoint is read or written then, H4.5).
     */
    private fun checkpointsFor(context: Context, token: RunToken, uri: Uri, language: String?, length: AudioDecoder.Length): CloudPassStore? {
        if (token.kind !in com.baba.callvault.transcription.RunKind.TRANSCRIPTION) return null
        val plan = if (length.declared) "seekable:${length.seekableMs}:${CloudSeam.CLOUD_OVERLAP_MS}"
        else "sequential:${ChunkPlan.TARGET_CHUNK_MS}:${CloudSeam.CLOUD_OVERLAP_MS}"
        val base = PassCheckpoint.cloudBase(context, token.name, uri, endpoint.transcriptionsUrl, endpoint.model, language, plan) ?: return null
        return CloudPassStore { mode -> PassCheckpoint.open(context, token.name, PassCheckpoint.cloudKey(base, mode), token.id) }
    }

    private fun refusalsOf(context: Context) =
        ContainerRefusals(context.getSharedPreferences(ContainerRefusals.PREFS_NAME, Context.MODE_PRIVATE))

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

    companion object {
        /**
         * Whether the passes already uploaded may stay for a resume: while the run is clear, or after a Yield or a SystemStop
         * (Android or the app asked it to step aside). Never after a Stop or a Delete: the user ended it, and a kept pass is a
         * stored piece of a call they gave up on.
         */
        internal fun mayKeep(interrupt: com.baba.callvault.transcription.Interrupt?): Boolean =
            interrupt == null || interrupt is com.baba.callvault.transcription.Interrupt.Yield ||
                interrupt is com.baba.callvault.transcription.Interrupt.SystemStop

        private const val TAG = "CV:CloudTranscribe"

        /** How far through the current recording, by finished passes; 0 when idle. Read by the worker. */
        @Volatile
        var progressPercent: Int = 0
            private set
    }
}
