/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import java.io.File
import android.os.SystemClock
import androidx.core.net.toUri
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.LibraryWords
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.interop.TranscriptSidecar
import com.baba.callvault.data.recordings.DriveTempCopy
import com.baba.callvault.data.recordings.ImportedRecording
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.TranscribeOnlyAudio
import com.baba.callvault.data.transcripts.SpeakerTurnsRepository
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry
import com.baba.callvault.data.transcripts.TranscribeAgainBackup
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.transcription.cloud.CloudEndpoint
import com.baba.callvault.transcription.cloud.CloudError
import com.baba.callvault.transcription.cloud.CloudWordLines
import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.transcription.model.TranscriptionModelOffer
import com.baba.callvault.server.speakers.OfflineSpeakerLabeller
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Turns audio into stored segments. Substituted in tests, because the real one loads a native
 * library a JVM test cannot.
 */
fun interface Transcriber {
    suspend fun transcribe(
        context: Context,
        uri: Uri,
        modelPath: String,
        language: String?,
        prompt: String?,
        /**
         * Offered every decoded chunk before the mono downmix, so who-spoke can be read out of the
         * decode that is happening anyway (issue #38). Null for none.
         */
        speakers: OfflineSpeakerLabeller?,
        /**
         * How to decode. [DecodeSettings.DEFAULT] for every ordinary run; something else only when
         * [WrongScriptRetry] is decoding a recording again because the first attempt came back in the
         * wrong alphabet.
         */
        settings: DecodeSettings,
    ): List<TranscriptSegment>
}

/**
 * Runs transcription over a list of recordings, one at a time, recording state as it goes.
 *
 * Everything here exists because the work is *slow*: a 30-minute call costs about 30 minutes of CPU
 * with the small model and over an hour with turbo. That single fact drives the design — progress is
 * committed per recording so an interrupted run resumes rather than restarts, one bad file cannot
 * stall the rest, and a stop request is honoured between recordings instead of an hour later.
 */
class TranscriptionRunner(
    private val context: Context,
    /** One recording's length. Injected for tests, which have no real audio to measure. */
    private val audioDurationMs: (Uri) -> Long = { uri -> AudioDecoder.durationMs(context, uri) },
    /**
     * The loudest sample (0.0 to 1.0) in the first minute of a recording, or null when it cannot be read.
     * Only asked when [TranscriptJunk] has fired, to log silence apart from a wrong language. Injected for tests.
     */
    private val peakLevel: (Uri) -> Double? = { uri -> peakOfFirstMinute(context, uri) },
    /**
     * Told how each recording ended, so something can say so out loud. Injected for tests, which have
     * no NotificationManager and must not need one to assert what a run stored.
     *
     * Only the three endings a user is owed a word about reach it — see [TranscriptNotice.Outcome].
     */
    private val onFinished: suspend (String, TranscriptNotice.Outcome) -> Unit =
        { displayName, outcome -> TranscriptNotifier.announce(context, displayName, outcome) },
    // Last, so `TranscriptionRunner(context) { ... }` still reads as "a runner with this transcriber".
    // A lambda rather than `TranscriptionEngine::transcribe`: the engine's `settings` parameter sits
    // between `prompt` and `speakers`, so a method reference no longer lines up with this interface.
    private val transcriber: Transcriber =
        Transcriber { ctx, uri, modelPath, language, prompt, speakers, settings ->
            TranscriptionEngine.transcribe(ctx, uri, modelPath, language, prompt, settings, speakers = speakers)
        }
) {

    private val dao get() = TranscriptDatabase.get(context).transcriptDao()

    /**
     * Set when a cloud run (issue #48) met a passing failure — rate limit, server error, no network —
     * and left its recording QUEUED for WorkManager's back-off instead of marking it failed. The batch
     * stops there: the next recording would meet the same wall.
     */
    var retryRequested: Boolean = false
        private set

    /**
     * Set when a passing cloud failure met the end of the retry budget (C70). That recording is failed, like any
     * other, but the batch stops there: the next recording would meet the same wall and every one of them would be
     * marked failed with its own notification. The rest stay as they were for the next sweep or tap.
     */
    private var stoppedAtCloudWall: Boolean = false

    /**
     * Set when a recording was left QUEUED by a system stop or a yield (G10 §2.5): resumable, never FAILED or DONE. The
     * worker returns retry for it and records the retry as a deferral (it bills nothing, so it may be kicked, r3 L3).
     */
    val systemStopped: Boolean get() = deferCause != null

    /** What the resumable stop waited for, so a kick restarts it only when that is resolved (G10-B r2, H1). */
    internal var deferCause: TranscriptionDeferrals.Cause? = null
        private set

    /** Puts a redo's kept transcript back (true when there was one). A test seam, so a failing write can be shown (G10-F r4). */
    @androidx.annotation.VisibleForTesting
    internal var restoreBackup: suspend (String) -> Boolean = { name -> TranscribeAgainBackup.restore(context, dao, name) }

    /** The FAILED mark of a tap that found the call only in Drive (G10-F r2). A test seam, so a failing write can be shown. */
    @androidx.annotation.VisibleForTesting
    internal var driveOnlyMark: suspend (String, String, String?) -> Unit = { name, modelId, language ->
        mark(name, TranscriptState.FAILED, modelId, language, RunnerSkipLines.FAILED_DRIVE_ONLY)
    }

    /** The FAILED mark of a tap whose Drive download failed (G10-F2). A test seam, so a failing write can be shown. */
    @androidx.annotation.VisibleForTesting
    internal var driveDownloadMark: suspend (String, String, String?) -> Unit = { name, modelId, language ->
        mark(name, TranscriptState.FAILED, modelId, language, RunnerSkipLines.FAILED_DRIVE_DOWNLOAD)
    }

    /**
     * The Drive download of a tap (G10 §7.5): the Drive URI, the file to write, the size Drive reported and "stop now". A test
     * seam, so a run can be shown without a Drive provider.
     */
    @androidx.annotation.VisibleForTesting
    internal var driveFetch: (Uri, File, Long, () -> Boolean) -> DriveTempCopy.Outcome =
        { driveUri, dest, sizeBytes, stop -> DriveTempCopy.download(context, driveUri, dest, sizeBytes, stop) }

    /** The catalog row a run decodes from: no row inside a success, a failure when the catalog cannot be read. A test seam. */
    @androidx.annotation.VisibleForTesting
    internal var catalogRow: suspend (String) -> Result<com.baba.callvault.data.recordings.db.RecordingEntry?> =
        { name -> RecordingCatalog.findResult(context, name) }

    /** What a yielded run stood aside for (G10 §2.5 Yield row): the worker holds it (§4.2) instead of retrying. */
    var yieldReason: YieldReason? = null
        private set

    /** Test seam: sees each run's token as it is created, before anything is decoded. */
    internal var onToken: (RunToken) -> Unit = {}

    /**
     * Transcribes each of [displayNames] in turn.
     *
     * @param shouldStop consulted between recordings; when it returns true the batch ends early and
     *   whatever finished stays finished.
     * @param onProgress announced before each recording is started, so something on screen can say
     *   what is happening during a run that may last hours.
     * @return how many recordings were transcribed.
     */
    suspend fun runBatch(
        modelId: String,
        modelPath: String,
        language: String?,
        displayNames: List<String>,
        shouldStop: () -> Boolean = { false },
        /** A cloud run may leave a passing failure QUEUED for a retry rather than FAILED. */
        canRetryLater: Boolean = false,
        /** Who asked, for the run tokens (G10 §2.0). A named run's request carries its own delete-stamp sequence. */
        request: RunRequest = RunRequest(),
        onProgress: suspend (completed: Int, total: Int, current: String) -> Unit = { _, _, _ -> }
    ): Int {
        var transcribed = 0
        var reached = 0
        stoppedAtCloudWall = false

        for (displayName in displayNames) {
            if (shouldStop()) {
                AppLogger.i(TAG, "Stopping after $transcribed recording(s); the rest stay queued")
                break
            }
            // Count recordings reached rather than transcribed: a skipped or failed one still moves
            // the run forward, and a counter that stalls on a bad file looks like a hang.
            onProgress(reached, displayNames.size, displayName)
            reached++
            if (runOne(modelId, modelPath, language, displayName, shouldStop, canRetryLater, request)) transcribed++
            if (systemStopped) {
                AppLogger.i(TAG, "Stopping the batch: the run was stopped by the system; the rest stay queued")
                break
            }
            if (retryRequested) {
                AppLogger.i(TAG, "Stopping the batch: the service asked to wait; the rest stay queued")
                break
            }
            if (stoppedAtCloudWall) {
                AppLogger.w(TAG, "Stopping the batch: the cloud service is refusing and the retries are used up; the rest stay queued")
                break
            }
        }

        return transcribed
    }

    /**
     * Transcribes one recording. Returns true when it finished and was stored.
     *
     * One [RunToken] per call (G10 §2.0, H1): created and registered before anything is decoded, used by the first decode
     * and every fallback, and unregistered in the outer `finally`, after the store. It is also the in-flight claim (§2.4).
     * How the run ended is decided from that token alone, read after the decode returns or throws and once more before
     * the store (§2.5): never from the exception type, a worker flag, or what the engine returned (H3).
     *
     * @param shouldStop the worker's `isStopped`. Read only to name a stop the token did not carry: that is Android or
     *   WorkManager stopping the work, a system stop, never a user's (H5). A user Stop writes the token first.
     */
    suspend fun runOne(
        modelId: String,
        modelPath: String,
        language: String?,
        displayName: String,
        shouldStop: () -> Boolean = { false },
        canRetryLater: Boolean = false,
        request: RunRequest = RunRequest(),
    ): Boolean {
        val isCloud = CloudEndpoint.isCloudEngineId(modelId)
        // Renamed since it was queued (G10 §3.2, L6): the token, claim, checkpoint and every store use the name it has NOW.
        // An unreadable catalog waits (resumable, the work is not consumed).
        val resolvedName = RenameForwarding.nameForRun(context, displayName) ?: run { deferCause = TranscriptionDeferrals.Cause.CATALOG_UNREAD; return false }
        val token = request.tokenFor(context, resolvedName, if (isCloud) RunEngine.CLOUD else RunEngine.ON_DEVICE)
        EngineRuns.register(token)
        onToken(token)
        try {
            return runToken(token, isCloud, modelId, modelPath, language, resolvedName, shouldStop, canRetryLater)
        } finally {
            EngineRuns.unregister(token)
            // The temporary Drive copy of a tap goes on EVERY exit (G10 §7.5): done, failed, stopped, cancelled or thrown.
            DriveTempCopy.delete(context, token.name, token.id)
        }
    }
    private suspend fun runToken(
        token: RunToken,
        isCloud: Boolean,
        modelId: String,
        modelPath: String,
        language: String?,
        displayName: String,
        shouldStop: () -> Boolean,
        canRetryLater: Boolean,
    ): Boolean {
        val shownName = Arg.recording(displayName)
        // The pre-check (G10 §2.2 step 1b, r2 M5): one read, before any mark(RUNNING), model load or decode.
        val current = when (val pre = RunPreCheck.check(context, token) { dao }) {
            is RunPreCheck.Proceed -> pre.current
            is RunPreCheck.Blocked -> {
                withContext(NonCancellable) {
                    RunPreCheck.settle(context, dao, token) { otherRequestExists(displayName, token.workId) }
                }
                CallEndLog.record(context, SafeLine.of(LibraryLines.RUN_LINE_NAMED, LibraryWords.word(pre.template), shownName))
                if (pre.tellUser) announce(displayName, TranscriptNotice.Outcome.Failed)
                return false
            }
            is RunPreCheck.StoreUnread -> {
                // An existing row waits QUEUED with its reason. No row is ever created here: the name may have been
                // deleted, and an unknown never re-creates anything (§0b Q5).
                if (pre.rowExists) withContext(NonCancellable) {
                    runCatchingSuspend { mark(displayName, TranscriptState.QUEUED, modelId, language, RunPreCheck.STORE_UNREAD_REASON) }
                        .onFailure { AppLogger.w(TAG, "Could not leave the row queued: ${it.javaClass.simpleName}") }
                }
                CallEndLog.record(context, SafeLine.of(LibraryLines.RUN_LINE_NAMED, LibraryWords.word(LibraryLines.RUN_NOT_RUN_STORE_UNREAD), shownName))
                deferCause = TranscriptionDeferrals.Cause.STORE_UNREAD
                return false
            }
        }
        // The checkpoint. A resumed run re-offers everything it was given, so finished work must be
        // recognised and skipped rather than paid for twice.
        if (current?.state == TranscriptState.DONE) {
            AppLogger.i(TAG, "$displayName is already transcribed; skipping")
            return false
        }

        // G10 §7.5 "Now" (#216): Drive-only and gone are told apart in the always-on log; an unreadable catalog is unknown and waits.
        val row = catalogRow(displayName).getOrElse {
            CallEndLog.record(context, SafeLine.of(LibraryLines.RUN_SKIPPED_CATALOG_UNREAD, shownName))
            deferCause = TranscriptionDeferrals.Cause.CATALOG_UNREAD
            return false
        }
        // G10 §7.5 (F2, #216): a TAP on a call that is only in Drive downloads it, and decodes the temporary copy. An after-call or
        // sweep run never downloads. A download that cannot be made falls into the skip below, with its own cause.
        var downloadFailed = false
        val uri = row?.localUri?.toUri() ?: (
            when (val copy = driveCopyFor(token, row, shownName, modelId, language, shouldStop)) {
                is DriveCopy.Ready -> copy.uri
                DriveCopy.Stopped -> return false
                DriveCopy.Failed -> { downloadFailed = true; null }
                DriveCopy.NotAsked -> null
            }
        ) ?: run {
            // Deleted between being queued and being reached, or only in Drive (an unattended run never downloads). A
            // "transcribe again" (#72) gets its finished row back rather than sitting queued.
            // Guarded (r4): a restore whose write fails must not end the run untold; it is then not "kept".
            var restoreFailed = false
            val previousKept = runCatchingSuspend { restoreBackup(displayName) }.getOrElse {
                restoreFailed = true
                CallEndLog.record(context, SafeLine.of(LibraryLines.RUN_EARLIER_TRANSCRIPT_NOT_RESTORED, Arg.cls(it), shownName))
                false
            }
            val line = if (row == null) LibraryLines.RUN_SKIPPED_GONE else LibraryLines.RUN_SKIPPED_DRIVE_ONLY
            // A failed download already told its own line (driveCopyFor).
            if (!downloadFailed) CallEndLog.record(context, SafeLine.of(line, shownName))
            // G10-F r2 (G-M3): a tap is the user waiting for words. Only in Drive and not downloadable, it fails visibly with its
            // cause; an unattended run only skips. A redo keeps its old transcript and says so.
            if (row != null && token.kind == RunKind.TAP) {
                withContext(NonCancellable) {
                    // Guarded (r3 L4): a failed write still tells the user; the row then keeps what it had.
                    val failureMark = if (downloadFailed) driveDownloadMark else driveOnlyMark
                    if (!previousKept && !restoreFailed) runCatchingSuspend { failureMark(displayName, modelId, language) }.onFailure {
                        CallEndLog.record(context, SafeLine.of(LibraryLines.RUN_DRIVE_ONLY_FAILURE_NOT_STORED, Arg.cls(it), shownName))
                    }
                    announce(
                        displayName,
                        when {
                            restoreFailed -> TranscriptNotice.Outcome.FailedPreviousNotRestored
                            previousKept -> TranscriptNotice.Outcome.FailedPreviousKept
                            else -> TranscriptNotice.Outcome.Failed
                        },
                    )
                }
            }
            return false
        }

        // No length limit: chunked decode keeps memory flat however long the call is (2.4.8), so a
        // long call is transcribed like any other. The tap warns how long that takes on the phone.
        val audioMs = audioDurationMs(uri)

        mark(displayName, TranscriptState.RUNNING, modelId, language)

        // Named before the words are decoded, so a brand or a contact is spelled rather than
        // guessed at. Best-effort: no glossary and no resolvable name simply means no prompt.
        val prompt = if (isCloud) null else runCatching { promptFor(displayName, language) }.getOrNull()
        // Length only, never the words: the prompt is a contact's name. Logged because a prompt in the
        // wrong script can turn the language pin off, and without this line a transcript in the wrong
        // language cannot be told apart from one that was never primed at all.
        AppLogger.i(TAG, "Prompt: ${prompt?.length ?: 0} char(s), language ${language ?: "auto"}")
        // Evidence only (R37): note a transcription that starts during a call or ring. Nothing yields to it.
        runCatching { context.getSystemService(AudioManager::class.java)?.mode }.getOrNull()
            ?.let { TranscriptionCallOverlap.lineFor(displayName, it) }
            ?.let { tellOverlap(it) }
        // Rides on the decode the transcription is about to do anyway, so a Shizuku recording gets
        // speaker labels for free -- its live capture never saw the raw channels (issue #38). Produces
        // nothing for a mono recording, which is every standalone one, and nothing where the encode
        // collapsed the channels. See OfflineSpeakerLabeller.
        val speakers = OfflineSpeakerLabeller()
        var firstDecodeMs = 0L
        var firstSetupMs = 0L
        // Each fallback is decoded at most once per recording (C177): the wrong-script pass and the junk pass walk
        // the same list with identical inputs, and the repeat is near-certain to give the same rejected output.
        val fallbackDecodes = HashMap<DecodeSettings, kotlin.Result<List<TranscriptSegment>>>()
        suspend fun decodeFallback(settings: DecodeSettings): List<TranscriptSegment> {
            fallbackDecodes[settings]?.let { return it.getOrThrow() }
            // A fallback of an interrupted run is never decoded (N2-118, #190): whatever it would give is not stored.
            if (token.isInterrupted) return emptyList()
            val outcome = try {
                kotlin.Result.success(transcriber.transcribe(context, uri, modelPath, language, prompt, null, settings))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                kotlin.Result.failure(t)
            }
            fallbackDecodes[settings] = outcome
            return outcome.getOrThrow()
        }
        // The fallbacks are whisper's decode settings. TinyASR has none, so decoding again would only give the same text.
        val isTinyAsr = TranscriptionModel.fromId(modelId)?.isTinyAsr == true
        val hasFallbacks = !isCloud && !isTinyAsr
        suspend fun decodeAll(): List<TranscriptSegment> {
            // small has no Cantonese token; whisper would reject the pin (BabApps item 117).
            check(isCloud || TranscriptionModelOffer.canDecodeId(modelId, language)) {
                if (isTinyAsr) "$modelId cannot transcribe $language"
                else "The small model cannot transcribe $language; pick a large-v3-turbo model"
            }
            val firstStartedAt = SystemClock.elapsedRealtime()
            val first = transcriber.transcribe(
                context, uri, modelPath, language, prompt, speakers, DecodeSettings.DEFAULT,
            )
            // Only this decode ran with DecodeSettings.DEFAULT like every ordinary run, so only it says how fast
            // this phone is. A retry's extra decodes and model loads would be learned as a slower phone (C144).
            // The engine's setup time is read now, before a retry overwrites it.
            firstDecodeMs = SystemClock.elapsedRealtime() - firstStartedAt
            firstSetupMs = TranscriptionEngine.lastSetupMs
            // An interrupted first decode is not judged at all: its partial list says nothing about the language.
            if (token.isInterrupted) return first
            // The language pin is a hint to whisper, not a guarantee: a Hebrew call came back in
            // English on two phones with nothing in the pipeline broken. See WrongScriptRetry.
            // Retries get no speaker detector — the first decode already heard the whole file, and
            // feeding it again would count every turn twice.
            val settled = if (!hasFallbacks || !WrongScriptRetry.shouldRetry(first, language, audioMs)) first
            else {
                AppLogger.w(TAG, "Transcript is not in the pinned language's script ($language); decoding again")
                WrongScriptRetry.recover(first, language, ::decodeFallback)
            }
            if (token.isInterrupted) return settled
            // One token said over and over, or only non-speech tags, is whisper not understanding the
            // audio, not a transcript (BabApps item 139). The same fallbacks are tried first; if none
            // gives words, the run FAILS instead of storing the junk as a finished transcript.
            val junk = TranscriptJunk.find(settled) ?: return settled
            val rescued = if (!hasFallbacks || audioMs !in 1..WrongScriptRetry.MAX_RETRY_AUDIO_MS) null
            else TranscriptJunk.recover(language, ::decodeFallback)
            if (rescued != null) {
                AppLogger.w(TAG, "'$displayName' came back as junk (${junk.forLog}, language ${language ?: "auto"}); a retry gave real words")
                return rescued
            }
            if (token.isInterrupted) return settled
            // Everything the next report needs to tell silence from a wrong language: the pin, the
            // model, how long the audio is and how loud it gets, and the token that repeated.
            val peak = runCatching { peakLevel(uri) }.getOrNull()
            AppLogger.w(
                TAG,
                "Junk transcript for '$displayName' not saved: ${junk.forLog}, " +
                    "language ${language ?: "auto"}, model $modelId, audio $audioMs ms, " +
                    "peak ${peak?.let { "%.4f".format(Locale.ROOT, it) } ?: "unknown"}, " +
                    "retried ${if (!hasFallbacks || audioMs !in 1..WrongScriptRetry.MAX_RETRY_AUDIO_MS) "no" else "yes"}"
            )
            throw TranscriptJunk.JunkTranscriptException(junk)
        }
        // On this phone the whole recording -- first decode plus every fallback -- runs inside ONE permit (M3), so no
        // summary or clip can load its model between two decodes of this call. A cloud run never takes it (§2.3).
        val attempt = runCatching {
            if (isCloud) withContext(token) { decodeAll() }
            else HeavyModelPermit.withPermit(token) { withContext(token) { decodeAll() } }
        }

        // How the run ended, from the token alone (§2.5). A stop the token does not carry is Android's or WorkManager's
        // (a lost constraint, an OS stop, a cancel): a system stop, which keeps everything (H5).
        val error = attempt.exceptionOrNull()
        // A decode that returned cleanly with the token clear is complete, whatever the worker is doing now: it is stored.
        if (!token.isInterrupted && error != null) {
            when {
                shouldStop() -> token.interrupt(Interrupt.SystemStop("worker stopped"))
                error is CancellationException -> token.interrupt(Interrupt.SystemStop("cancelled"))
            }
        }
        token.interrupt?.let { stop ->
            endInterrupted(token, stop, modelId, language)
            if (error is CancellationException) throw error
            return false
        }
        return attempt.fold(
            onSuccess = { decoded ->
                // Checked once more before the store (§2.5). Only a terminal reason blocks it here: the decode returned with
                // the token clear, so the result is complete, and a system stop arriving now has nothing to resume.
                token.interrupt?.takeIf { it.isTerminal }?.let { stop ->
                    endInterrupted(token, stop, modelId, language)
                    return false
                }
                // Pinned Cantonese is written in Hong Kong Traditional whatever whisper (or a cloud
                // service) answered in; every other language is stored as it came (BabApps item 117).
                // Pinned Chinese on a zh-HK / zh-TW / zh-Hant phone or app likewise (BabApps item 125); zh-CN never.
                val conversion = ChineseScript.forTranscript(language ?: token.detectedLanguage, ChineseScript.effectiveLocale())
                val segments = if (conversion == null) decoded else decoded.map { ChineseScript.convert(it, conversion) }
                // BEFORE `labelled()`, which reads the turns straight back out to put a speaker on
                // each segment. Storing them after -- where this first went -- left the turns in the
                // database and every segment unlabelled: the data was right and arrived too late to
                // be used. Measured on the OP9, 2026-09-20: 31 turns stored, 0 segments labelled.
                //
                // Guarded, so a failure here costs the labels and never the transcript.
                withContext(NonCancellable) {
                    runCatching {
                        val turns = speakers.finish()
                        AppLogger.i(TAG, "Speaker channels read as ${speakers.separation()}; ${turns.size} turn(s)")
                        SpeakerTurnsRepository.storeFromRecording(context, displayName, turns)
                    }.onFailure { AppLogger.w(TAG, "Speaker labels skipped: ${it.message}") }
                }
                // The store (§2.2 step 3.1): stamp check, words, DONE row and verify mark in ONE transaction. A throw stores
                // nothing and leaves the run resumable (the §2.5 system-stop row), never FAILED on a guess.
                val labelled = segments.labelled(displayName, isCloud)
                var verified = RunStore.Outcome.KEPT
                val stored = try {
                    withContext(NonCancellable) {
                        RunStore.store(context, token, labelled) { at ->
                            TranscriptEntry(displayName, TranscriptState.DONE, modelId, language ?: token.detectedLanguage, at, null)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.w(TAG, "Could not store '$displayName': ${e.javaClass.simpleName}")
                    endInterrupted(token, Interrupt.SystemStop("store unreadable"), modelId, language)
                    return false
                }
                when (stored) {
                    RunStore.Interrupted -> {
                        endInterrupted(token, token.interrupt ?: Interrupt.UserStop, modelId, language)
                        return false
                    }
                    RunStore.StampBlocked -> {
                        withContext(NonCancellable) {
                            RunPreCheck.settle(context, dao, token) { otherRequestExists(displayName, token.workId) }
                        }
                        CallEndLog.record(context, SafeLine.of(LibraryLines.RUN_NOT_STORED_DELETED_AFTER_REQUEST, shownName))
                        return false
                    }
                    is RunStore.Stored -> {
                        // Verify (step 3.2): a delete that landed during the store, or a recording gone without a cascade,
                        // undoes this run's rows; an unreadable catalog keeps them with the durable mark.
                        verified = withContext(NonCancellable) { RunStore.verify(context, token, stored) }
                        // Stored (DONE) or undone: either way the finished passes are spent (§4.4).
                        PassCheckpoint.deleteFor(context, listOf(displayName))
                        if (verified == RunStore.Outcome.UNDONE) return false
                    }
                }
                // The summary of the transcript this one replaces goes only now that the new one is stored, and
                // before the sidecar below, which mirrors it (C73). A run that failed, was stopped or was
                // junk never gets here, so the old summary stays next to the old words it was written from.
                if (TranscribeAgainBackup.summaryDeleteWanted(context, displayName)) {
                    withContext(NonCancellable) {
                        runCatching { TranscriptDatabase.get(context).summaryDao().deleteFor(displayName) }
                            .onFailure {
                                AppLogger.w(TAG, "Could not delete the old summary of '$displayName': ${it.message}")
                                CallEndLog.record(context, SafeLine.of(LibraryLines.RUN_OLD_SUMMARY_NOT_DELETED, shownName, Arg.failure(it)))
                            }
                    }
                }
                TranscribeAgainBackup.clear(context, displayName)
                // Mirror the finished transcript (+ notes/summary) to a file beside the audio, when the
                // user has turned on sidecar backups, and on to Drive (issue #49: transcription runs AFTER the
                // audio was uploaded, so this is the only point the transcript sidecar can be sent). One writer,
                // device and Drive (G11-A applyFor); guarded inside; NonCancellable so a stopping worker still writes it.
                withContext(NonCancellable) { TranscriptSidecar.applyFor(context, displayName) }
                // A file the user imported to read rather than to keep loses its audio HERE, and
                // nowhere else — after the words and the DONE row are both written, on the success
                // path alone. Every other way out of this function (a stop, an abort, a failure, a
                // refusal for length) has already returned, so none of them can destroy the only
                // copy of a recording in exchange for nothing.
                //
                // NonCancellable for the same reason the abort cleanup above is: by the time this
                // runs the worker may already be stopping, and a half-done delete would leave a file
                // with no catalog row — invisible to the app and to every sweep that walks the
                // catalog rather than the folder.
                // Only once the recording is confirmed (r2 H1g): a pending verify keeps the import's audio, and the
                // app-start settle deletes it when the mark clears.
                if (verified == RunStore.Outcome.KEPT) withContext(NonCancellable) {
                    TranscribeOnlyAudio.deleteAfterTranscript(context, displayName)
                }
                // Whether the audio is gone is asked of the CATALOG, not of that call's return value: that answers "a file was
                // found and removed", false on a phone where the file was already deleted by hand, though the library lost the
                // recording (`forgetName` ran either way). It cannot drift from TranscribeOnlyAudio's own verdict, and a second
                // copy of the rule that decides whether somebody's only copy is destroyed is what it avoids.
                // Row 62 (BabApps #528): only a CONFIRMED recording (KEPT) can have lost its audio here; a pending verify kept it.
                val audioGone = verified == RunStore.Outcome.KEPT && ImportedRecording.isTranscribeOnly(displayName) &&
                    withContext(NonCancellable) { localUriFor(displayName) } == null
                // What it really cost on this phone, so the next estimate is measured rather than
                // inherited from whatever hardware the published figure came from.
                // Not from a resumed run (M8): it would divide the time of the passes that ran by the whole audio length.
                if (!isCloud && token.resumedPasses > 0) CallEndLog.record(context, SafeLine.of(LibraryLines.RUN_SPEED_NOT_LEARNED))
                else if (!isCloud) recordSpeed(modelId, audioMs, firstDecodeMs, firstSetupMs)
                // Count, never content: a transcript is the substance of a private call.
                AppLogger.i(TAG, "Transcribed '$displayName' (${segments.size} segment(s))")
                // After the words, the DONE row and the audio decision are all settled, so the
                // notification can never be the first thing to claim a transcript exists. Inside
                // NonCancellable and guarded: a shade that cannot be written to is not a reason to
                // unwind a finished transcription.
                withContext(NonCancellable) {
                    announce(
                        displayName,
                        if (audioGone) TranscriptNotice.Outcome.StoredAndAudioDeleted
                        else TranscriptNotice.Outcome.Stored,
                    )
                }
                true
            },
            onFailure = { failure ->
                if (canRetryLater && failure is CloudError && failure.isRetryable) {
                    // Not a failure of this recording: the service or the network will be back. QUEUED
                    // keeps it in line for the retry, with the reason on the row for anyone who looks.
                    AppLogger.w(TAG, "Will retry '$displayName' later: ${failure.message}")
                    mark(displayName, TranscriptState.QUEUED, modelId, language, failure.message)
                    retryRequested = true
                } else {
                    // A passing failure with no retry left: this recording fails, but the batch stops (C70).
                    if (failure is CloudError && failure.isRetryable) stoppedAtCloudWall = true
                    AppLogger.w(TAG, "Failed to transcribe '$displayName': ${failure.message}")
                    // A failed "transcribe again" (#72) keeps the transcript it was meant to replace.
                    val previousKept = TranscribeAgainBackup.restore(context, dao, displayName)
                    TranscribeAgainBackup.forgetSummaryChoice(context, displayName)
                    if (!previousKept) {
                        mark(displayName, TranscriptState.FAILED, modelId, language, failure.message)
                    }
                    // An on-device failure is final: its passes go. A cloud refusal keeps them (r2 M6): the key protects them
                    // and the 7-day prune bounds them, so the user's retry tap does not re-upload or re-bill passes 0..k−1.
                    if (!isCloud) PassCheckpoint.deleteFor(context, listOf(displayName))
                    // A failure was as silent as a success until now: the row gained a red icon on a
                    // page the user had been given no reason to open. Only a real failure reaches here
                    // — a stop, an abort and a refusal for length have all returned above.
                    announce(
                        displayName,
                        when {
                            previousKept -> TranscriptNotice.Outcome.FailedPreviousKept
                            // Stored as FAILED with the code (CloudError.HTTP_OK_NEEDED), so the OK finds it and re-queues it.
                            failure is CloudError && failure.isHttpOkNeeded -> TranscriptNotice.Outcome.FailedNeedsHttpOk
                            failure is TranscriptJunk.JunkTranscriptException -> TranscriptNotice.Outcome.FailedNoSpeech
                            else -> TranscriptNotice.Outcome.Failed
                        },
                    )
                }
                false
            }
        )
    }

    /** What [driveCopyFor] found: a copy to decode, none (the download failed), a stop already settled, or nothing to ask. */
    private sealed interface DriveCopy {
        data class Ready(val uri: Uri) : DriveCopy
        data object Failed : DriveCopy
        data object Stopped : DriveCopy
        data object NotAsked : DriveCopy
    }

    /**
     * Runs the blocking Drive [fetch] so a stop ends the WAIT, not only the next buffer (r1 M1): the call runs interruptibly on IO,
     * and a watcher cancels it when the token is interrupted or the worker is told to stop, which interrupts the thread blocked
     * in the bounded join (it then closes the stream). The caller's own cancellation interrupts it the same way. A fetch
     * that was cut short this way answers [DriveTempCopy.Outcome.Interrupted].
     */
    private suspend fun fetchInterruptibly(
        token: RunToken,
        shouldStop: () -> Boolean,
        fetch: (stop: () -> Boolean) -> DriveTempCopy.Outcome,
    ): DriveTempCopy.Outcome = kotlinx.coroutines.coroutineScope {
        val stopped = { token.isInterrupted || shouldStop() }
        val work = async(Dispatchers.IO) { kotlinx.coroutines.runInterruptible { fetch { stopped() || !isActive } } }
        val watcher = launch {
            while (!stopped()) delay(DRIVE_STOP_WATCH_MS)
            work.cancel()
        }
        try {
            work.await()
        } catch (e: CancellationException) {
            // Our own watcher cut the wait short (the scope is still active): a stop. A cancelled caller keeps unwinding.
            if (!isActive) throw e
            DriveTempCopy.Outcome.Interrupted
        } finally {
            watcher.cancel()
        }
    }

    /**
     * The download of a tap on a call that is only in Drive (G10 §7.5, F2). [DriveCopy.NotAsked] for every other run and row.
     * The copy is [DriveTempCopy.fileFor] (token id), removed by [runOne]'s `finally`. A stop while copying is settled here, as
     * the decode's own stop would be, and a cancelled worker still unwinds.
     */
    private suspend fun driveCopyFor(
        token: RunToken,
        row: com.baba.callvault.data.recordings.db.RecordingEntry?,
        shownName: Arg,
        modelId: String,
        language: String?,
        shouldStop: () -> Boolean,
    ): DriveCopy {
        val driveUri = row?.driveUri
        if (row == null || row.localUri != null || driveUri == null || token.kind != RunKind.TAP) return DriveCopy.NotAsked
        val dest = DriveTempCopy.fileFor(context, token.name, token.id)
        val outcome = fetchInterruptibly(token, shouldStop) { stop ->
            driveFetch(driveUri.toUri(), dest, row.driveSizeBytes ?: 0L, stop)
        }
        return when (outcome) {
            is DriveTempCopy.Outcome.Ready -> {
                CallEndLog.record(context, SafeLine.of(LibraryLines.RUN_DRIVE_COPY_FETCHED, Arg.bytes(outcome.bytes), shownName))
                DriveCopy.Ready(Uri.fromFile(outcome.file))
            }
            is DriveTempCopy.Outcome.NotReady -> {
                CallEndLog.record(context, SafeLine.of(LibraryLines.RUN_DRIVE_COPY_NOT_READY, Arg.code(outcome.failure), shownName))
                DriveCopy.Failed
            }
            DriveTempCopy.Outcome.Interrupted -> {
                if (!token.isInterrupted) token.interrupt(Interrupt.SystemStop(if (shouldStop()) "worker stopped" else "cancelled"))
                token.interrupt?.let { endInterrupted(token, it, modelId, language) }
                kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.ensureActive()
                DriveCopy.Stopped
            }
        }
    }

    /**
     * The interrupt rows of G10 §2.5. A yielded or system-stopped run is never FAILED or DONE, whatever a fallback swallowed
     * or the engine returned; only a Stop button and a delete are terminal.
     */
    private suspend fun endInterrupted(token: RunToken, stop: Interrupt, modelId: String, language: String?) {
        val displayName = token.name
        val safe = Arg.recording(displayName)
        // NonCancellable: by now the coroutine is usually cancelled, and a plain suspend call would abandon the very
        // cleanup this exists to do.
        withContext(NonCancellable) {
            when (stop) {
                is Interrupt.Delete -> {
                    // The recording (or its text) is gone: nothing of this run stays, and the backup is never restored.
                    dao.deleteFor(displayName)
                    PassCheckpoint.deleteFor(context, listOf(displayName))
                    TranscribeAgainBackup.clear(context, displayName)
                    val what = if (stop.scope == Interrupt.Delete.Scope.TEXT) LibraryLines.RUN_STOPPED_TEXT_DELETED else LibraryLines.RUN_STOPPED_RECORDING_DELETED
                    CallEndLog.record(context, SafeLine.of(what, safe, Arg.code(token.kind)))
                }
                Interrupt.UserStop -> {
                    // Today's stop path. A "transcribe again" (#72) gets its previous transcript back: its words never
                    // left. A row that is already finished is never deleted here: Stop's own cleanup can restore it first
                    // and forget the backup, and deleting then threw the old words away (OP9, 2026-11-05).
                    if (!TranscribeAgainBackup.restore(context, dao, displayName) &&
                        dao.findTranscript(displayName)?.state != TranscriptState.DONE
                    ) dao.deleteFor(displayName)
                    TranscribeAgainBackup.forgetSummaryChoice(context, displayName)
                    // A Stop is the user's: the next run starts over (§2.5).
                    PassCheckpoint.deleteFor(context, listOf(displayName))
                    AppLogger.i(TAG, "Transcription of '$displayName' was stopped; left for a later run")
                }
                is Interrupt.SystemStop, is Interrupt.Yield -> {
                    // Resumable: the row waits in the queue, the backup of a redo is untouched, and the retry is a deferral.
                    // Updates an existing row only, never inserts one (r2 item 4): a cascade that deleted the row
                    // during the run must not see it come back.
                    dao.requeue(displayName, System.currentTimeMillis())
                    deferCause = if (stop is Interrupt.Yield) TranscriptionDeferrals.Cause.YIELD else TranscriptionDeferrals.Cause.SYSTEM_STOP
                    if (stop is Interrupt.Yield) yieldReason = stop.reason
                    CallEndLog.record(
                        context,
                        if (stop is Interrupt.Yield) SafeLine.of(LibraryLines.RUN_YIELDED, Arg.code(stop.reason), token.passLabelArg, Arg.code(token.kind))
                        else SafeLine.of(LibraryLines.RUN_INTERRUPTED, Arg.line(stop.codeLine()), token.passLabelArg, Arg.code(token.kind)),
                    )
                }
            }
        }
    }

    private fun tellOverlap(line: SafeLine) {
        CallEndLog.record(context, line)
    }

    /**
     * Tells [onFinished] how one recording ended, never letting that reporting break the run.
     *
     * Wrapped because the report is the least important thing that happens here: the transcript is
     * already stored, and a NotificationManager that throws — a phone with notifications disabled at
     * the OS level, a binder call that fails while the system is busy — must not turn a finished
     * transcription into a failed batch entry.
     */
    private suspend fun announce(displayName: String, outcome: TranscriptNotice.Outcome) {
        runCatching { onFinished(displayName, outcome) }
            .onFailure {
                // Cancellation is not a reporting failure and must never be swallowed here: this is
                // a suspend call, so a stop arriving mid-report surfaces as a CancellationException,
                // and catching it would leave the coroutine running after it had been cancelled.
                if (it is CancellationException) throw it
                AppLogger.w(TAG, "Could not report '$displayName' as $outcome: ${it.message}")
            }
    }

    /** Folds one run's observed cost into this phone's stored figures for [modelId]. */
    private fun recordSpeed(modelId: String, audioMs: Long, elapsedMs: Long, reportedSetupMs: Long) {
        // The two halves of a run, learned separately because they scale differently: setup costs
        // the same whatever the call's length, and only the rest is per-second work. A run that
        // never reported its setup leaves this at zero, which charges the whole run as work — the
        // old behaviour, and pessimistic rather than wrong.
        val setupMs = reportedSetupMs.coerceIn(0L, elapsedMs)
        val workMs = elapsedMs - setupMs

        val measured = TranscriptionEstimate.measure(audioMs, workMs) ?: return
        val prefs = AppPreferences(context)
        // Speeds measured under a different thread policy describe a machine that no longer exists.
        // Discarded here rather than averaged away, which would quote a wrong estimate on each of
        // the next several runs while it converged.
        //
        // The count the run ACTUALLY used, not a fresh reading: preferredThreadCount() derives from
        // online cores, which a phone varies with thermal state, so asking again here could report a
        // policy no run ever used and wipe every stored figure on the strength of it.
        prefs.setRtfCalibrationThreads(
            TranscriptionEngine.lastThreadCount.takeIf { it > 0 }
                ?: TranscriptionEngine.preferredThreadCount()
        )
        val model = TranscriptionModel.fromId(modelId)
        val blended = TranscriptionEstimate.blend(
            stored = prefs.getTranscriptionRtf(modelId),
            measured = measured,
            // The MODEL'S published figure, never `measured`. Passing the measurement here handed
            // `blend` its own rejected value as the safe default, so an impossible reading — a
            // half-second clip that paid a full model load, say — was stored as this phone's
            // permanent speed and quoted back as "about 3 hours" for a two-minute call (issue #26).
            fallback = model?.realTimeFactor ?: TranscriptionEstimate.DEFAULT_RTF,
        )
        prefs.setTranscriptionRtf(modelId, blended)

        // Only learned when the engine actually reported it; a zero means "not timed", and storing
        // that as a fixed cost of nothing would under-quote every short call from here on.
        val blendedLoad = if (setupMs > 0L) {
            TranscriptionEstimate.blendLoadMs(
                stored = prefs.getTranscriptionLoadMs(modelId),
                measured = setupMs,
                fallback = model?.seedLoadMs ?: setupMs,
            ).also { prefs.setTranscriptionLoadMs(modelId, it) }
        } else {
            prefs.getTranscriptionLoadMs(modelId)
        }

        AppLogger.i(
            TAG,
            "Measured %.2fx real time for %s (setup %d ms, work %d ms over %d ms of audio); stored %.2fx, load %s"
                .format(measured, modelId, setupMs, workMs, audioMs, blended, blendedLoad?.toString() ?: "unmeasured")
        )
    }

    /**
     * The words to expect for [displayName]: who the call is with.
     *
     * The contact is looked up the same way the list does it, so the prompt names the person by the
     * name shown on screen rather than by a number.
     */
    private suspend fun promptFor(displayName: String, language: String?): String? {
        // One name from the file name and one contact lookup, not a pass over the whole library (R45).
        val contact = withContext(Dispatchers.IO) { ContactNameResolver.nameFor(context, displayName) }
        return TranscriptionPrompt.build(contact, language)
    }

    /**
     * Whether another unfinished request for [displayName] exists, other than [ownWork] (§2.2 step 1b, r3 L2). Any
     * unfinished tapped-chain work counts as "maybe": rows carry no request identity, so the answer errs to keeping the
     * row. Null when WorkManager does not answer in time: the row is then left for releaseStaleWork.
     */
    private suspend fun otherRequestExists(displayName: String, ownWork: java.util.UUID?): Boolean? =
        withContext(Dispatchers.IO) {
            runCatchingSuspend {
                val manager = androidx.work.WorkManager.getInstance(context)
                val named = manager.getWorkInfosForUniqueWork(TranscriptionScheduler.AFTER_CALL_WORK_PREFIX + displayName)
                    .get(WORK_QUERY_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
                val tapped = manager.getWorkInfosForUniqueWork(TranscriptionControl.TAP_WORK_PREFIX + displayName)
                    .get(WORK_QUERY_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
                // The 2.5.1 shared chain may hold a run of any recording (§3.10).
                val legacy = manager.getWorkInfosForUniqueWork(TranscriptionScheduler.MANUAL_WORK_NAME)
                    .get(WORK_QUERY_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
                (named + tapped + legacy).any { it.id != ownWork && !it.state.isFinished }
            }.getOrNull()
        }

    private suspend fun localUriFor(displayName: String): Uri? =
        RecordingCatalog.all(context)
            .firstOrNull { it.displayName == displayName }
            ?.localUri
            ?.toUri()

    private suspend fun mark(
        displayName: String,
        state: TranscriptState,
        modelId: String,
        language: String?,
        errorMessage: String? = null
    ) {
        dao.upsertTranscript(
            TranscriptEntry(
                displayName = displayName,
                state = state,
                modelId = modelId,
                language = language,
                updatedAt = System.currentTimeMillis(),
                errorMessage = errorMessage
            )
        )
    }

    /**
     * Turns whisper's segments into rows, attributing each to the side that spoke it where the
     * capture recorded who was talking.
     *
     * The turns are read once per recording rather than per segment, and their absence is the
     * ordinary case rather than an error: a mono capture, a daemon too old to report them, or any
     * call recorded before speaker tracking existed simply yields unlabelled rows — which is what
     * every transcript looked like until now.
     *
     * Labels are the neutral `A`/`B`, never a name. Which side is the user is resolved when the
     * transcript is displayed, so a mapping learned tomorrow improves the transcripts stored today
     * and a mapping lost never leaves a wrong name behind.
     */
    private suspend fun List<TranscriptSegment>.labelled(
        displayName: String, isCloud: Boolean
    ): List<TranscriptSegmentEntry> {
        val turns = SpeakerLabeller.decode(SpeakerTurnsRepository.turnsFor(context, displayName))
        // Cloud parts are words. On-device parts are stretches separated by VAD pauses.
        val lines = if (isCloud) CloudWordLines.merge(this, turns)
        else SpeakerTurnLines.merge(flatMap { SpeakerSeamSplit.joinSameSpeaker(it, turns) }, turns)
        if (lines.size != size) {
            AppLogger.i(TAG, "Laid $size segment(s) out as ${lines.size} row(s), one per turn")
        }
        val speakers = SpeakerLabeller.labelAll(turns, lines.map { it.startMs to it.endMs })

        return lines.mapIndexed { index, segment ->
            TranscriptSegmentEntry(
                displayName = displayName,
                startMs = segment.startMs,
                endMs = segment.endMs,
                text = segment.text,
                speaker = speakers.getOrNull(index)
            )
        }
    }

    private companion object {
        const val TAG = "CV:TranscriptionRunner"

        /** How long a WorkManager answer is waited for: past it the answer is UNREAD, which keeps rows. */
        const val WORK_QUERY_SECONDS = 5L

        /** How often a Drive download looks for a stop while it waits on the provider. */
        const val DRIVE_STOP_WATCH_MS = 250L

        /** How much of the recording's start is read to find its loudest sample: bounded, so a long call costs the same. */
        const val PEAK_PROBE_MS = 60_000L

        /** Loudest sample, 0.0 to 1.0, of the first [PEAK_PROBE_MS] of [uri]; null when it cannot be decoded. */
        fun peakOfFirstMinute(context: Context, uri: Uri): Double? = runCatching {
            val audio = AudioDecoder.decodeRange(context, uri, 0L, PEAK_PROBE_MS).audio
            if (audio.isEmpty()) 0.0 else audio.maxOf { kotlin.math.abs(it) }.toDouble()
        }.getOrNull()
    }
}

/** The runner's always-on lines for a recording it has nothing on the phone to decode for (G10 §7.5 "Now", #216). */
internal object RunnerSkipLines {
    /** The catalog has the recording, but only in Drive: an unattended run never downloads (only a confirmed tap does, G10-F2). */
    const val DRIVE_ONLY = "skipped: no device copy (Drive only)"

    /** The catalog has no row for it: deleted between being queued and being reached. */
    const val GONE = "skipped: recording gone"

    /** The catalog could not be read: unknown, so the run waits and is asked again (never "gone"). */
    const val CATALOG_UNREAD = "skipped: recordings list unread; the run waits"

    /** The stored cause (`errorMessage`) of a tap that found the recording only in Drive: the row says "Only in Drive" (G10-F r2). */
    const val FAILED_DRIVE_ONLY = "cv:drive_only"

    /** The stored cause of a tap whose Drive download failed (G10-F2): the row says "Could not download the call from Drive". */
    const val FAILED_DRIVE_DOWNLOAD = "cv:drive_download"
}
