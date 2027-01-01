/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.baba.callvault.server.speakers.OfflineSpeakerLabeller
import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.SafeLine
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

/**
 * The single entry point for turning a recording into text.
 *
 * Everything is serialised onto one dedicated thread, for two independent reasons: whisper.cpp
 * forbids concurrent access to a context at all, and a second concurrent job would only fight the
 * first for cores it is already saturating — two jobs would take roughly twice as long each rather
 * than finishing any sooner.
 *
 * Runs in the app process. It must never be invoked from the privileged recorder daemon.
 */
object TranscriptionEngine {

    /**
     * Whether a recording is being transcribed right now.
     *
     * Exists so background work can stand aside. Transcription saturates the CPU for minutes, and
     * anything else decoding audio at the same time both slows it down and poisons the timing the
     * estimate calibrates from — a factor learned while something else was stealing cores is wrong
     * for every run afterwards.
     */
    val isRunning: Boolean
        // From the permit, so it is true from the moment a run acquires it: the model load is covered (G10 §2.3).
        get() = HeavyModelPermit.holder.value?.engine == RunEngine.ON_DEVICE

    /**
     * What the last run spent getting ready before it looked at any audio: loading the model, and
     * unpacking the VAD model on the first run of the app's life.
     *
     * Reported rather than inferred, because it is the one part of a run whose cost does not scale
     * with the length of the call — and folding it into the per-second rate is what made a
     * ten-second clip measure as an impossibly slow phone (issue #26). Zero when the last run never
     * reached setup, which callers must read as "unknown" rather than as "instant".
     */
    @Volatile
    var lastSetupMs: Long = 0L
        private set

    /**
     * The thread count the last run actually used.
     *
     * Recorded because `preferredThreadCount()` reads *online* cores, which a phone varies with
     * thermal state — so asking again after the run can report a policy no run ever used, and
     * discard every stored speed on the strength of it.
     */
    @Volatile
    var lastThreadCount: Int = 0
        private set


    private const val TAG = "CV:Transcribe"

    private val dispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cv-transcribe").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    /**
     * Threads to hand whisper.cpp: every core.
     *
     * Measured on the OP12 (SM8650, 6 performance + 2 efficiency cores) with `large-v3-turbo-q5_0` —
     * 4 threads 140.4 s, 6 threads 99.2 s, 8 threads 95.9 s. Using the efficiency cluster too was
     * fastest, so the "prefer performance cores" rule this was originally designed with is
     * deliberately NOT implemented. Do not reintroduce it without fresh measurements.
     *
     * Clamped to at least 1: `availableProcessors()` may change between calls and has been observed
     * returning nonsense, and whisper.cpp divides work by whatever it is handed.
     */
    /**
     * How many threads to give whisper, from a core count.
     *
     * **Not every core.** Phone CPUs are heterogeneous — the OP12's eight are six performance cores
     * and two efficiency cores — and ggml synchronises its threads at every layer. A thread pinned
     * to a little core therefore does not add its share of work; it makes the other five wait for it
     * at each barrier. Using all eight measured slower than using the big ones alone, and burned the
     * little cores' power for the privilege.
     *
     * Two are left out, which lands on exactly the performance cores of the common 6+2 phones, and
     * degrades sensibly elsewhere: a 4-core phone gets 2, a single-core one still gets 1. Capped at
     * six because past that the gains flatten while contention with the rest of the phone does not.
     *
     * Changing this changes how long a run takes, so it invalidates the speed this device has
     * already calibrated — see [TranscriptionEstimate].
     */
    fun threadCountFor(availableProcessors: Int): Int =
        (availableProcessors - RESERVED_CORES).coerceIn(1, MAX_THREADS)

    /** Left for the OS, the UI and whatever else the phone is doing while this runs. */
    private const val RESERVED_CORES = 2

    /** Past this, ggml's gains flatten while contention with the rest of the phone does not. */
    private const val MAX_THREADS = 6

    fun preferredThreadCount(): Int = threadCountFor(Runtime.getRuntime().availableProcessors())

    /**
     * How far through the current recording whisper is, 0-100. Zero when nothing is running.
     *
     * Gated on [whisperActive] rather than read straight from native, because the native counter is
     * a global that survives the run that filled it. It is zeroed when `whisper_full` is entered —
     * but loading the model and decoding the audio happen first and take seconds, and a poller
     * asking during that window used to get the PREVIOUS run's figure. Re-transcribing therefore
     * opened at the last run's percentage rather than at nothing, which reads as a job already
     * nearly done. The doc above promised zero; only this keeps the promise.
     */
    fun progressPercent(): Int {
        if (!whisperActive) return 0
        // Scaled across the whole call, not the current chunk. whisper only knows about the slice it
        // was handed, so on a long call an unscaled reading would climb to 100% and start again at
        // every seam — which reads as a stall, or worse, as a finished job that then keeps running.
        val total = chunkCount
        if (total <= 1) return WhisperNative.progressPercent()
        val done = chunkIndex * 100
        return ((done + WhisperNative.progressPercent()) / total).coerceIn(0, 100)
    }

    /** How many passes this run takes, and which one is under way. Both 0 when nothing is running. */
    @Volatile private var chunkCount: Int = 0
    @Volatile private var chunkIndex: Int = 0

    /** True only while native decoding is actually under way — see [progressPercent]. */
    @Volatile
    private var whisperActive: Boolean = false

    /**
     * A run is stopped through its own [RunToken] only (G10 §2.0): there is no app-wide abort flag any more, so one run's
     * Stop can never be cleared by, or leak into, another run. The engine reads the token at every native entry.
     */

    /**
     * Decodes one pass; returns the VAD path the successful decode used (null after a VAD-off retry).
     * Throws when whisper failed a pass nobody asked to stop, logging why first (C42).
     */
    private fun decodePass(
        token: RunToken, spurious: (SafeLine) -> Unit,
        ptr: Long, audio: FloatArray, threads: Int, language: String?, prompt: String?,
        vadModelPath: String?, settings: DecodeSettings, pass: Int, passes: Int,
    ): String? = runCatching {
        // The run's own sticky interrupt, read after a failed pass (never a global flag): a yield or a system stop makes
        // whisper's -6/-8/-9 read as interrupted, not as a failed pass (H3); a native abort nobody asked for is spurious.
        WhisperResult.runPass(
            vadModelPath, { EngineAbortCheck.isInterrupted(token, EngineRuns.whisper, spurious) }, pass, passes, { AppLogger.w(TAG, it.render()) },
        ) { vad ->
            WhisperNative.transcribe(ptr, audio, threads, language, prompt, vad, settings.beamSize, settings.maxTextCtx)
        }
    }.onFailure { AppLogger.w(TAG, "${it.message}; the transcript is not stored as complete") }.getOrThrow()

    /**
     * Transcribes [uri] using the model at [modelPath].
     *
     * @param language ISO code such as "he", or null to auto-detect. Passing the wrong language is
     *   not a soft failure — decoding Hebrew as English yields confident nonsense.
     * @return segments in order, or **empty when nothing was recognised**. Callers must surface that
     *   as "no speech detected" rather than as a successful empty transcript; reporting only what was
     *   actually observed is the same rule the VoIP capture path follows.
     */
    /**
     * Transcribes one buffer of 16 kHz mono float, on an already-loaded model.
     *
     * **Only the chunking benchmark uses this.** Production transcribes a whole recording through
     * [transcribe]; the orchestration that would cut a call into passes deliberately does not live in
     * this class, because the first attempt at it shipped and made real transcripts worse — timestamps
     * that did not match the audio, and repeated lines. It is back only where it can be measured
     * against the whole-file result on the same recording, which is what should have settled it before
     * it ever reached a phone.
     *
     * Exposed rather than duplicated: a benchmark that re-implemented the native call would be
     * measuring its own copy of the pipeline, and the two would drift apart.
     *
     * @param audio 16 kHz mono, in [-1, 1].
     * @return segments with times relative to **this buffer**, not to any larger recording.
     */
    fun transcribeBuffer(
        /** The benchmark's own run (kind TAP), holding the permit (G10 §0b Q14). */
        token: RunToken,
        ptr: Long,
        audio: FloatArray,
        language: String?,
        prompt: String?,
        vadModelPath: String?,
        settings: DecodeSettings,
    ): List<TranscriptSegment> {
        HeavyModelPermit.assertHeldBy(token)
        try {
            EngineRuns.whisper.begin(token)
            if (token.isInterrupted) return emptyList()
            whisperActive = true
            val vadUsed = try {
                decodePass(token, { AppLogger.w(TAG, it.render()) }, ptr, audio, preferredThreadCount(), language, prompt, vadModelPath, settings, 1, 1)
            } finally {
                whisperActive = false
            }
            return readSegments(ptr, vadOn = vadUsed != null)
        } finally {
            EngineRuns.whisper.end(token)
        }
    }

    /**
     * The run that just finished, as segments in the timeline of the audio it was given.
     *
     * One reader for both callers, so the single-buffer path the harness measures and the chunked path
     * the app runs cannot drift apart in what they do to whisper's output:
     *  - [SpeechGapSnap] puts a line stamped inside a removed pause back where it was spoken (#25);
     *  - [SpeakerSeamSplit.atSeams] offers the places a line could be cut, for the runner to settle once
     *    it has the speaker turns. Guarded: a native layer that cannot give words costs the cut, never
     *    the transcript.
     */
    private fun readSegments(ptr: Long, vadOn: Boolean): List<TranscriptSegment> {
        val speech = speechStretches(ptr, vadOn)
        val indexed = (0 until WhisperNative.segmentCount(ptr)).map { i ->
            i to TranscriptSegment(
                startMs = WhisperNative.segmentStartMs(ptr, i),
                endMs = WhisperNative.segmentEndMs(ptr, i),
                text = WhisperNative.segmentText(ptr, i).trim(),
            )
        }.filter { (_, segment) -> segment.text.isNotEmpty() }

        val snapped = SpeechGapSnap.apply(indexed.map { it.second }, speech)
        return snapped.mapIndexed { position, segment ->
            val words = runCatching {
                SpeakerSeamSplit.parseWords(WhisperNative.segmentWords(ptr, indexed[position].first))
            }.getOrDefault(emptyList())
            SpeakerSeamSplit.atSeams(segment, words, speech)
        }
    }

    /**
     * The stretches of speech the VAD kept, in original audio time, or empty when it was not used.
     *
     * Feeds [SpeechGapSnap], which puts a line stamped inside a removed pause back where it was
     * actually spoken — issue #25.
     */
    private fun speechStretches(ptr: Long, vadOn: Boolean): List<SpeechGapSnap.Speech> {
        if (!vadOn) return emptyList()
        return runCatching {
            (0 until WhisperNative.vadSegmentCount(ptr)).map { i ->
                SpeechGapSnap.Speech(
                    startMs = WhisperNative.vadSegmentStartMs(ptr, i),
                    endMs = WhisperNative.vadSegmentEndMs(ptr, i),
                )
            }
        }.onFailure { AppLogger.w(TAG, "Could not read the VAD stretches: ${it.message}") }
            .getOrDefault(emptyList())
    }

    /** TinyASR's pointer, or 0. It needs its voice detector, so a detector that could not be unpacked is a failed load. */
    private fun loadTinyAsr(context: Context, modelPath: String, threads: Int): Long {
        val vadPath = VadModel.ensureTinyAsrExtracted(context) ?: return 0L
        return TinyAsrNative.load(modelPath, vadPath, threads.coerceAtMost(TINYASR_MAX_THREADS))
    }

    /** Past this TinyASR gains nothing worth the heat: it is already many times faster than the call is long. */
    private const val TINYASR_MAX_THREADS = 4

    /**
     * One TinyASR pass over [audio], in its own timeline. [DecodeSettings] and the prompt are whisper's and do not apply.
     * Empty when the run was interrupted; throws, as [decodePass] does, when the pass failed and nobody asked it to stop.
     */
    private fun tinyAsrPass(
        token: RunToken, spurious: (SafeLine) -> Unit, ptr: Long, audio: FloatArray, language: String?, pass: Int, passes: Int,
    ): List<TranscriptSegment> {
        requireNotNull(language) { "TinyASR must be told the language" }
        whisperActive = true
        val words = try {
            TinyAsrNative.transcribe(ptr, audio, language)
        } finally {
            whisperActive = false
        }
        if (words != null) return TinyAsrWords.segments(words)
        if (EngineAbortCheck.isInterrupted(token, EngineRuns.whisper, spurious)) return emptyList()
        AppLogger.w(TAG, "TinyASR failed on pass $pass/$passes; the transcript is not stored as complete")
        error("TinyASR failed on pass $pass/$passes")
    }

    suspend fun transcribe(
        context: Context,
        uri: Uri,
        modelPath: String,
        language: String?,
        /** Words to expect — see [TranscriptionPrompt]. Null for none. */
        prompt: String? = null,
        /**
         * How to decode. Overridden only by the instrumented benchmark, which measures variants of
         * it against each other — see [DecodeSettings] for what each field costs and buys.
         */
        settings: DecodeSettings = DecodeSettings.DEFAULT,
        /**
         * Offered every decoded chunk before the mono downmix, so who-spoke can be worked out from the
         * decode this call is already doing (issue #38). Null for none — which is what a caller that
         * does not want speaker labels passes, and what every test passes.
         */
        speakers: OfflineSpeakerLabeller? = null,
    ): List<TranscriptSegment> {
        // Every entry comes with its run's token, and runs inside that run's permit (G10 §2.0, §2.3): fail fast otherwise.
        val token = RunToken.required()
        HeavyModelPermit.assertHeldBy(token)
        return withContext(dispatcher) { transcribeHeld(token, context, uri, modelPath, language, prompt, settings, speakers) }
    }

    private fun transcribeHeld(
        token: RunToken, context: Context, uri: Uri, givenModelPath: String, givenLanguage: String?, prompt: String?,
        settings: DecodeSettings, speakers: OfflineSpeakerLabeller?,
    ): List<TranscriptSegment> {
        // The handover in (r2 M1): this run becomes the holder, the native flag is cleared once, and this run's own sticky
        // interrupt is re-asserted. Never per pass (N2-118). The handover out is in the finally, before the permit goes.
        val spurious: (SafeLine) -> Unit = { line ->
            AppLogger.w(TAG, line.render())
            com.baba.callvault.system.diagnostics.CallEndLog.record(context, line)
        }
        try {
        EngineRuns.whisper.begin(token)
        // A run that was interrupted while it waited never loads the model.
        if (token.isInterrupted) return emptyList()
        // Cut the call into passes so peak memory stops depending on its length: one slice is decoded
        // and held at a time. A call short enough to fit in a single pass produces exactly one chunk
        // covering the whole file, which is byte-for-byte the behaviour that existed before — the
        // common case pays none of this.
        // The DECLARED length plans seekable passes (C122). A container that declares none cannot be sought, so every
        // pass after the first would decode nothing: such a file is walked once, front to back, in windows instead.
        val length = runCatching { AudioDecoder.length(context, uri) }.getOrDefault(AudioDecoder.Length.UNKNOWN)
        val sequential = !length.declared
        val plan = if (sequential) emptyList() else ChunkPlan.plan(length.seekableMs)
        chunkCount = if (sequential) ChunkPlan.plan(length.ms).size else plan.size
        chunkIndex = 0
        if (sequential) {
            AppLogger.i(TAG, "Transcribing ${length.ms / 1000}s (length not declared) in sequential passes of up to ${ChunkPlan.TARGET_CHUNK_MS / 1000}s")
        } else if (plan.size > 1) {
            AppLogger.i(TAG, "Transcribing ${length.ms / 1000}s in ${plan.size} passes of up to ${ChunkPlan.TARGET_CHUNK_MS / 1000}s")
        }

        // Setup starts here: everything from this point to the first chunk is a cost the run pays
        // once, whatever the length of the call.
        lastSetupMs = 0L
        val setupStartedAt = SystemClock.elapsedRealtime()
        val libDir = context.applicationInfo.nativeLibraryDir
        val isTinyAsr = TranscriptionModel.entries.any { it.isTinyAsr && it.fileName == File(givenModelPath).name }
        val threads = preferredThreadCount()
        // TinyASR is told the language, so "Detect automatically" listens to the start of the call first. The answer can
        // name another of its files than the one the run was given. No speech at all: nothing was recognised.
        val detected = if (!isTinyAsr || givenLanguage != null) null else {
            val choice = TinyAsrLanguage.detect(context, uri, length, threads.coerceAtMost(TINYASR_MAX_THREADS)) { token.isInterrupted }
            choice as? TinyAsrLanguage.Found ?: return emptyList()
        }
        token.detectedLanguage = detected?.language
        val language = detected?.language ?: givenLanguage
        val modelPath = detected?.let { TinyAsrLanguage.pathOf(it.model, givenModelPath) } ?: givenModelPath
        val ptr = if (isTinyAsr) {
            loadTinyAsr(context, modelPath, threads)
        } else {
            // systemInfo loads the ggml backends under the shared gate, so a summary starting at the same
            // moment cannot register them at the same time (C83).
            NativeBackendGate.shared.ensureLoaded("whisper") { WhisperNative.systemInfo(libDir) }
            WhisperNative.initContext(modelPath, libDir)
        }
        if (ptr == 0L) error("Could not load the speech model at $modelPath")
        try {
            lastThreadCount = threads
            // Extracted here rather than at startup: it costs a file copy once in the app's
            // lifetime, and this is the only place that needs it. Null when it could not be
            // unpacked, which decodes exactly as the app did before VAD existed.
            val vadModelPath = if (settings.useVad && !isTinyAsr) VadModel.ensureExtracted(context) else null
            // Setup ends here — the next thing this does is decode audio. Captured before the loop
            // so a run aborted part-way still leaves an honest figure behind.
            lastSetupMs = SystemClock.elapsedRealtime() - setupStartedAt
            AppLogger.i(
                TAG,
                "Transcribing with $threads threads, lang=${language ?: "auto"}, $settings " +
                    "(setup took ${lastSetupMs} ms)",
            )

            val all = mutableListOf<TranscriptSegment>()

            // One pass of the engine over [audio], whose text is trusted from [chunk] on (chunk.decodeFromMs is where the audio
            // REALLY started, which a seek may have moved earlier than planned).
            fun passOver(audio: FloatArray, chunk: ChunkPlan.Chunk, index: Int, total: Int): List<TranscriptSegment> {
                // A slice decoded after a Stop is never handed to the engine (N2-118).
                if (token.isInterrupted) return emptyList()
                token.passIndex = index + 1
                token.passCount = total
                if (isTinyAsr) return ChunkPlan.stitch(tinyAsrPass(token, spurious, ptr, audio, language, index + 1, total), chunk)
                // Bracketed as tightly as possible around the native call: outside it, the counter
                // still holds whatever the previous run left behind.
                whisperActive = true
                val vadUsed = try {
                    decodePass(token, spurious, ptr, audio, threads, language, prompt, vadModelPath, settings, index + 1, total)
                } finally {
                    whisperActive = false
                }

                // Logged because a missing VAD model is not an error to whisper.cpp — it decodes
                // everything instead — so zero here on a run that asked for VAD is the only signal
                // that the trimming did not happen.
                if (vadUsed != null) {
                    AppLogger.i(TAG, "VAD kept ${WhisperNative.vadSegmentCount(ptr)} speech stretches")
                }

                // Before the chunk offset is added, so the stretches and the segments are in the same
                // (chunk-local) timeline — issue #25.
                val raw = readSegments(ptr, vadOn = vadUsed != null)

                // Stitched against where the audio REALLY started. Using the planned offset instead would skew every
                // timestamp in the chunk by up to one sync interval.
                return ChunkPlan.stitch(raw, chunk)
            }

            // Finished passes are kept and a resumed run skips them (G10 §4.4); every pass is still decoded, for the
            // labeller. Only the first DEFAULT decode of a transcription run (never a fallback or a clip) is checkpointed.
            fun checkpoint(plan: String): PassCheckpoint.Session? =
                if (speakers != null && settings == DecodeSettings.DEFAULT && token.kind in RunKind.TRANSCRIPTION) {
                    PassCheckpoint.open(
                        context, token.name,
                        PassCheckpoint.onDeviceKey(context, token.name, uri, modelPath, vadModelPath, language, prompt, settings, plan),
                        token.id,
                    )
                } else null

            if (sequential) {
                var passes = 0
                val resume = SequentialResume(checkpoint(PassCheckpoint.SEQUENTIAL_PLAN))
                all += resume.run(
                    isInterrupted = { token.isInterrupted },
                    walk = { labelFrom, stopWalk, onWindow ->
                        var offered = 0
                        try {
                            AudioDecoder.decodeWindows(
                                context, uri,
                                onInterleaved = speakers?.let { labeller ->
                                    { pcm, len, channels, rate, startMs ->
                                        // A window the labeller already heard in a walk a doubt cut short is not offered twice.
                                        if (offered++ >= labelFrom) {
                                            runCatching { labeller.accept(pcm, len, channels, rate, startMs) }
                                                .onFailure { AppLogger.w(TAG, "speaker labelling skipped this pass: ${it.message}") }
                                        }
                                        Unit
                                    }
                                },
                                shouldStop = { token.isInterrupted || stopWalk() },
                            ) { window ->
                                passes = window.index + 1
                                chunkIndex = window.index
                                if (passes > chunkCount) chunkCount = passes
                                token.passIndex = passes
                                token.passCount = chunkCount
                                if (window.audio.isEmpty()) AppLogger.w(TAG, "Pass $passes decoded no audio")
                                onWindow(SequentialResume.Window(window.index, window.audio, window.chunk))
                            }
                        } catch (e: InterruptedException) {
                            // A doubt ends this walk on purpose; a stop goes on to the runner as before.
                            if (!stopWalk() || token.isInterrupted) throw e
                        }
                    },
                    whisper = { audio, chunk, index -> passOver(audio, chunk, index, chunkCount) },
                )
                token.resumedPasses = resume.resumed
                if (passes == 0) AppLogger.w(TAG, "The recording decoded no audio")
            } else {
                val resume = PassResume(checkpoint(PassCheckpoint.seekablePlan(length.seekableMs)).takeIf { plan.all { it.endMs > 0L } }, plan)
                all += resume.run(
                    isInterrupted = { token.isInterrupted },
                    decode = { index, feedLabeller ->
                        chunkIndex = index
                        token.passIndex = index + 1
                        token.passCount = plan.size
                        // Decoded here, inside the loop, and released at the end of it. This is the whole
                        // point: only one slice is ever on the heap. Shared with the cloud path — see ChunkDecode.
                        val slice = ChunkDecode.decode(context, uri, plan, index, speakers.takeIf { feedLabeller }) { token.isInterrupted }
                        if (slice.audio.isEmpty()) AppLogger.w(TAG, "Pass ${index + 1}/${plan.size} decoded no audio")
                        PassResume.Slice(slice.startMs, slice.audio)
                    },
                    whisper = { audio, chunk, index -> passOver(audio, chunk, index, plan.size) },
                )
                token.resumedPasses = resume.resumed
                if (resume.resumed > 0) AppLogger.i(TAG, "Resumed from a checkpoint: ${resume.resumed} of ${plan.size} pass(es) kept")
            }

            return all.also { AppLogger.i(TAG, "Produced ${it.size} segments across ${if (sequential) chunkCount else plan.size} pass(es)") }
        } finally {
            if (isTinyAsr) TinyAsrNative.free(ptr) else WhisperNative.freeContext(ptr)
        }
        } finally {
            // The handover out, after the run's last native call and before the runner releases the permit.
            EngineRuns.whisper.end(token)
            chunkCount = 0
            chunkIndex = 0
        }
    }
}
