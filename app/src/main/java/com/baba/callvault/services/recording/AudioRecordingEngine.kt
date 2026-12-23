/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.integrations.scrcpy.AudioSettingResolver
import android.app.Service
import com.baba.callvault.integrations.scrcpy.ServerExtractor
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.documentfile.provider.DocumentFile
import com.baba.callvault.R
import com.baba.callvault.server.DaemonSessionOwnership
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingMetadata
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.CallStartAdbPolicy
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioMuxer
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioSource
import com.baba.callvault.integrations.scrcpy.ScrcpyClient
import com.baba.callvault.integrations.scrcpy.ScrcpyLauncher
import com.baba.callvault.server.DaemonStereo
import com.baba.callvault.server.DirectAudioRecorderSession
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.data.health.CapturedCaptureLevels
import com.baba.callvault.data.transcripts.CapturedSpeakerTurns
import com.baba.callvault.services.recording.verdict.CapturePath
import com.baba.callvault.services.recording.verdict.FinishState
import com.baba.callvault.server.CaptureLevels
import com.baba.callvault.services.recording.handoff.HandoffReceiver
import com.baba.callvault.services.recording.handoff.HandoffWrapFault
import com.baba.callvault.services.recording.handoff.HandoffSource
import com.baba.callvault.services.recording.handoff.HandoffStopPlan
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.diagnostics.CallWords
import com.baba.callvault.system.storage.CutOffRescueWorker
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.StagingNote
import com.baba.callvault.system.storage.LiveStagingFiles
import com.baba.callvault.system.storage.WaitingRecordings
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.RecordingFileNameFormatter
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.templates.MiscLines
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallEndLines
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.RescueLines
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Date

/**
 * Manages the audio recording pipeline, including the connection to the ADB transport, reading from the audio pipe,
 * parsing scrcpy-server custom stream format, and writing to the output container via [ScrcpyAudioMuxer].
 *
 * Call [startPipeline] to initialize and start the recording, and [release] to clean up resources when done.
 */
class AudioRecordingEngine {

    companion object {
        private const val TAG = "CV:AudioRecordingEngine"

        /**
         * The capture path's word for the route lines, from the flags [CallEndLog.capturePathName] reads; the same table, as
         * typed words (CallPathSafeLogGoldenTest holds the two equal for every flag combination).
         */
        internal fun pathWord(appCallMix: Boolean, handoff: Boolean, daemon: Boolean, expectsDirect: Boolean): Arg = CallWords.word(pathTemplate(appCallMix, handoff, daemon, expectsDirect))
        internal fun pathTemplate(appCallMix: Boolean, handoff: Boolean, daemon: Boolean, expectsDirect: Boolean): CallEndLines = when {
            appCallMix -> CallEndLines.CAPTURE_PATH_APP_CALL_MIX
            handoff -> CallEndLines.CAPTURE_PATH_HANDOFF
            daemon && expectsDirect -> CallEndLines.CAPTURE_PATH_DAEMON_DIRECT
            daemon -> CallEndLines.CAPTURE_PATH_DAEMON_SCRCPY
            else -> CallEndLines.CAPTURE_PATH_LOCAL_SCRCPY
        }

        /** How often the daemon-mode liveness watch re-checks that the daemon's binder is alive. */
        private const val DAEMON_LIVENESS_POLL_MS = 2000L

        /**
         * How long to give a dispatched start before asking whether it actually began.
         *
         * Long enough that an ordinary start has finished — the daemon does the AudioRecord and
         * encoder setup on a worker after the call returns — and short enough to be inside almost
         * any real call. Too eager would report a slow start as a failure; too patient would miss
         * the answer on short calls, which then read as STOPPED and stay quiet.
         */
        private const val CAPTURE_START_CHECK_MS = 3000L

        /** How often an empty file is looked at again, until it is written to or the start check's bound passes. */
        private const val CAPTURE_WRITE_RECHECK_MS = 4000L

        /** How long a phone call's start waits for an app call's recording to stop (C1). Past it: a failed start, said so. */
        private const val OWNER_RELEASE_WAIT_MS = 8_000L

        /** Capture rate for the resilient-recording (handoff) path — matches DirectAudioRecorderSession. */
        private const val HANDOFF_SAMPLE_RATE = 48000

        /** How long a background finish waits for a handoff encoder, or the recorder's encoder, still writing at the call's end. */
        private const val LATE_FINISH_MS = 60_000L

        /** How often the background finish asks the recorder for its finish line (BabApps #432, §2c). */
        private const val LATE_POLL_MS = 500L

        /** The release's ping of the recorder is bounded at this; no answer means the recorder is not alive for this call. */
        private const val RELEASE_PING_CAP_MS = 1_500L

        /** The bound of the end-of-call read of the recorder's composite records (the same kind of read as the takeover trace). */
        private const val COMPOSITE_TRACE_READ_MS = 1_500L

        /** How long a just-dispatched app-call capture is watched for a failed open. */
        private const val VOIP_START_CONFIRM_MS = 1_000L
        private const val VOIP_START_POLL_MS = 100L
    }

    /**
     * Parses the raw byte stream that arrives from the shell process pipe.
     *
     * Calls the attached callbacks with parsed audio packets and stream metadata.
     */
    var scrcpyClient: ScrcpyClient? = null
    @Volatile internal var localStreamEnd: com.baba.callvault.server.StreamEndFact? = null // did the local stream end by itself (BabApps #701)

    /** Writes scrcpy decoded audio packets into the output container (OPUS/AAC). */
    var scrcpyAudioMuxer: ScrcpyAudioMuxer? = null

    /** Metadata captured during the [startPipeline] and locked. Used for checks in [release] if we need to query call logs for the final file name if phone number is empty. */
    var initializationMetadata: RecordingMetadata? = null
        set(value) {
            if (field == null) {
                field = value
            } else {
                AppLogger.w(TAG, "Attempt to overwrite recording session metadata ignored. THIS SHOULD NOT HAPPEN. Original: $field, New: $value")
            }
        }

    /**
     * Active [ScrcpyLauncher] instance that owns the ADB shell stream and audio socket.
     * Created in [startPipeline] and stopped in [release].
     */
    private var scrcpyLauncher: ScrcpyLauncher? = null

    /**
     * Write-access file descriptor for the output file.
     * This is kept open for the duration of the recording so [ScrcpyAudioMuxer] can write to it,
     * and is closed in [release] after the muxer finalizes the container header.
     */
    var outputPfd: ParcelFileDescriptor? = null

    /**
     * The AAC journal's fd (G02-E §2b) until a recorder start takes it (the app's copy is then closed). The resilient (handoff) and the
     * local-ADB paths run without a journal in this round: their raws fall to the parser repair, raw kept.
     */
    private var journalPfd: ParcelFileDescriptor? = null

    /** The handoff path's journal sink, closed if that path falls back before its encoder ran (idempotent close). */
    @Volatile private var handoffJournalForFallback: com.baba.callvault.media.journal.JournalSink? = null

    /**
     * The journal as an app-side sink (the handoff encoder, the local-ADB scrcpy muxer): owns the fd, closed with the writer's muxer,
     * or by the caller when that start does not happen. None when there is no journal fd.
     */
    private fun takeJournalSink(context: Context): com.baba.callvault.media.journal.JournalSink {
        val fd = takeJournal() ?: return com.baba.callvault.media.journal.JournalSink.None
        return runCatching<com.baba.callvault.media.journal.JournalSink> {
            com.baba.callvault.media.journal.StreamJournalSink(ParcelFileDescriptor.AutoCloseOutputStream(fd), android.os.SystemClock::elapsedRealtime) {
                CallEndLog.record(context, it)
            }
        }.getOrElse { runCatching { fd.close() }; com.baba.callvault.media.journal.JournalSink.None }
    }

    /** Hands the journal fd to one start; null after (each start gets it at most once). */
    private fun takeJournal(): ParcelFileDescriptor? = journalPfd.also { journalPfd = null }

    /**
     * URI of the current recording file (the FINAL destination in the user's SAF folder).
     * Used to delete the file if recording fails to start mid-initialization.
     */
    var currentRecordingUri: Uri? = null

    /**
     * Application context captured in [startPipeline], used by [release] to finalise a staged recording
     * (copy the internal temp into the SAF file) without changing the [release]/[cancel] signatures.
     */
    private var appContext: Context? = null

    /**
     * Non-null only when the chosen SAF provider refused `"rw"` and we recorded into this app-private
     * temp file instead (see [SafHelper.createAudioFile]). [release] copies it into [currentRecordingUri]
     * write-only once the container is finalised, then deletes it. Null on the normal direct-to-SAF path.
     */
    private var stagingFile: File? = null

    /**
     * Where the staged recording will be published when the container is finalised.
     *
     * Held rather than derived because the destination document does not exist yet: nothing is created
     * in the user's folder until there is a complete recording to put there. See
     * [SafHelper.createAudioFile].
     */
    private var pendingFolderUri: Uri? = null
    private var pendingFileName: String? = null
    private var pendingMimeType: String? = null

    /** The recording is kept in CallVault's own storage because the folder was not usable (review N5). */
    private var isWaitingOutput = false

    /**
     * After [release]: the recording kept in waiting storage (the folder was not usable at the start, or saving into it
     * failed at the end), still owned and waiting for its after-call steps; null otherwise. Review N5 / 2026-11-20.
     */
    var waitingRecording: File? = null
        private set

    /** After [release]: the waiting recording held no audio and was removed. */
    var waitingEmpty = false
        private set

    /** After [release]: the staged recording held no audio, so nothing was published (review C37). */
    var capturedNothing = false
        private set

    /**
     * #403: this call's staged file was marked for the cut-off rescue, which publishes it, so the release neither published nor
     * discarded it. The call has a file, only not a document yet: the service must not report "no file" for it.
     */
    @Volatile
    var rescueHasFile = false
        private set

    /**
     * The exact number of audio bytes captured this session, when known reliably — set only after a
     * STAGED recording is successfully copied to its destination (we measured the internal temp before
     * copying). Null on the direct-to-SAF path (there the destination file's own length is authoritative).
     *
     * The empty-recording guard MUST prefer this over re-reading the destination's length: cloud SAF
     * providers (Google Drive, …) report length 0 immediately after a write (async upload), which would
     * otherwise make a real recording look empty and get deleted.
     */
    var lastCapturedByteCount: Long? = null
        private set

    /**
     * Active codec enum resolved from the user's preference and confirmed by the stream header.
     * Updated once [ScrcpyClient.AudioPacketListener.onMetadataReceived] fires.
     * Defaults to [ScrcpyAudioCodec.OPUS] as a safe initial value before the stream header is read.
     */
    var currentCodecEnum: ScrcpyAudioCodec = ScrcpyAudioCodec.OPUS

    /**
     * When this recording's file was named. A later rename (the call-log number fallback) must reuse it:
     * naming it again with "now" would stamp the call with the time it ENDED, and Honor's phone app (#56)
     * matches a recording to its call by that time.
     */
    var currentStartedAt: Date? = null

    /**
     * Coroutine scope for reading from the audio pipe data returned by the ADB transport.
     * Initialised in [startPipeline] and cancelled in [release].
     */
    var audioPipeReadScope: CoroutineScope? = null

    /**
     * The active pipe reading job.
     * We keep a reference so we can wait to finish reading any late bytes during [release].
     */
    var audioPipeReadJob: Job? = null

    /**
     * Whether this session is recording via the persistent privileged daemon (the default + only
     * intended path) vs the local scrcpy fallback. Set true in [startPipeline] when the daemon accepts
     * the recording; false only when the daemon was unavailable and we fell back to the local pipeline.
     * When true the daemon owns scrcpy + muxing and the local muxer/launcher/scope are never created,
     * so [release] must skip their teardown.
     */
    private var daemonMode: Boolean = false

    /**
     * Whether a daemon-mode recording is currently live. In [daemonMode] there is no local
     * [audioPipeReadJob] to reflect liveness, so callers (e.g. RecordingForegroundService's
     * `isCurrentlyRecording`) must consult this instead. Set true once the daemon's `startRecording`
     * is dispatched, cleared in [release].
     */
    @Volatile
    var daemonRecording: Boolean = false
        private set

    /**
     * Whether this session records via the resilient-recording (audio-handoff, Option B) path: the app
     * holds the live capture + encodes locally, so the recording survives the daemon dying mid-call. Set
     * true once the handoff establishes; like [daemonRecording] there is no local pipe-read job, so
     * `isCurrentlyRecording` must consult this. Mutually exclusive with [daemonMode].
     */
    val handoffRecording: Boolean get() = handoffRecordingFlag.get()
    private val handoffRecordingFlag = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Told once, at once, when the resilient capture ends for good while the call may still be up (review C33). Set by the
     * owning service before [startPipeline], like [onDaemonLostDuringRecording]. The argument is the always-on line.
     */
    var onHandoffCaptureEnded: ((SafeLine) -> Unit)? = null

    /** How long [release] waits for the encoder before the call end moves on; tests shorten it. */
    internal var handoffStopJoinMs: Long = 8000L

    enum class LateOutcome { NONE, PUBLISHED, FAILED_RAW_KEPT, INTERRUPTED }

    /** How [completeLateFinish] ended; [LateOutcome.NONE] before it has. */
    @Volatile var lateOutcome: LateOutcome = LateOutcome.NONE
        private set

    /** Whether the file the encoder left opens as audio; tests replace it. See [probeLateFile]. */
    internal var lateFileProbe: (() -> Boolean)? = null

    /** Where a file that could not be finished is kept for good, with its note: never deleted by any sweep. */
    private fun rawKeepDir(context: Context): File = File(context.filesDir, "unfinished_recordings").apply { mkdirs() }

    /** True when the staged file (or, with no staging, the file in the folder) opens and has an audio track. */
    private fun probeLateFile(): Boolean = runCatching {
        val extractor = android.media.MediaExtractor()
        try {
            val staged = stagingFile
            val ctx = appContext
            val uri = currentRecordingUri
            when {
                staged != null -> extractor.setDataSource(staged.path)
                ctx != null && uri != null -> ctx.contentResolver.openFileDescriptor(uri, "r")?.use { extractor.setDataSource(it.fileDescriptor) }
                    ?: return@runCatching false
                else -> return@runCatching false
            }
            (0 until extractor.trackCount).any { extractor.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
        } finally {
            runCatching { extractor.release() }
        }
    }.getOrDefault(false)

    /**
     * Moves the staged raw file (and its note) out of the staging folder so nothing publishes or deletes it as a normal call.
     * Returns whether it was moved; when it was not (no context, or both the rename and the copy failed) the file is left where
     * it is, so the caller keeps it registered as live and no sweep or rescue touches it.
     */
    private fun keepRawFile(): Boolean {
        val staged = stagingFile ?: return true
        val ctx = appContext
        stagingFile = null
        pendingFolderUri = null
        pendingFileName = null
        pendingMimeType = null
        if (ctx == null) { AppLogger.e(TAG, "No context to keep the raw file; it stays at ${staged.path}"); return false }
        val target = File(rawKeepDir(ctx), staged.name)
        val moved = (rawFileMover ?: ::moveRaw)(staged, target)
        if (moved) runCatching { StagingNote.fileFor(staged).takeIf { it.exists() }?.let { it.renameTo(StagingNote.fileFor(target)) } }
        // The sample journal travels with its raw (G02-E, brief correction 3), so the repair can rebuild it exactly.
        if (moved) runCatching {
            com.baba.callvault.media.journal.AacJournal.fileFor(staged).takeIf { it.exists() }
                ?.renameTo(com.baba.callvault.media.journal.AacJournal.fileFor(target))
        }
        AppLogger.e(TAG, "Kept the raw audio of a recording that could not be finished: ${if (moved) target.path else "left at ${staged.path}"}")
        // G02-E: the repair worker takes it from there (it waits while a call is up, before taking anything).
        if (moved) com.baba.callvault.system.storage.repair.CutOffRepairWorker.kick(ctx)
        val rawKept: SafeLine = SafeLine.of(if (moved) CallLines.ENG_RAW_KEPT else CallLines.ENG_RAW_KEPT_NOT_MOVED, Arg.recording(staged.name))
        CallEndLog.record(ctx, rawKept)
        return moved
    }

    private fun moveRaw(from: File, to: File): Boolean =
        runCatching { from.renameTo(to) }.getOrDefault(false) ||
            runCatching { from.copyTo(to, overwrite = true); from.delete(); true }.getOrDefault(false)

    /** The encoder a release gave up waiting for, until [completeLateFinish] has seen it end. */
    @Volatile private var lateEncoder: Thread? = null

    /** That handoff encoder's result, read once it has ended: whether the file was really finished, and its levels (§2b). */
    @Volatile private var lateEncoderResult: java.util.concurrent.Future<com.baba.callvault.services.recording.handoff.HandoffEncoder.Result>? = null

    /**
     * The recorder session whose file was still being finished at release (BabApps #432, §2c): its finish-line id, and the
     * recorder that answers for it. Null when there is none.
     */
    private class LateRecorderFinish(val id: Long, val recorder: com.baba.callvault.server.IRecorderService, val finalNow: Boolean = false, val firstAnswer: String? = null)

    internal val speakerLate get() = lateRecorder != null
    internal var mixSpeakerLevels: CaptureLevels? = null
        private set
    internal var speakerReadFailed = false
        private set
    @Volatile private var lateRecorder: LateRecorderFinish? = null
    /** Test hook: the late poll's interval. */
    internal var latePollMsForTest: Long = LATE_POLL_MS
    /**
     * The levels of a file finished late (a late handoff encoder's own result, or the recorder's diagnostics re-read after its
     * late finish), for the verdict; null when none were measured. Read after [completeLateFinish].
     */
    /**
     * This call's capture session (N2-050): what the capture measures (speaker turns, levels) is stored under it, and the call
     * end takes exactly this entry, so a back-to-back call can neither take nor wipe it.
     */
    val captureSessionId: Long = com.baba.callvault.server.CaptureSessionIds.next()
    @Volatile var lateLevels: com.baba.callvault.server.CaptureLevels? = null
        private set
    /** The staged file registered as live while the encoder is still writing it, so the rescue worker leaves it alone. */
    private var lateStaging: File? = null
    /**
     * True when [release] returned while an encoder was still writing the file: the handoff encoder (review C110) or the
     * recorder's (BabApps #432). The caller must run [completeLateFinish] off the main thread and only then read
     * [currentRecordingUri] and the other results.
     */
    val isFinishingLate: Boolean get() = lateEncoder != null || lateEncoderResult != null || lateRecorder != null || decodeWanted
    /**
     * Waits for the encoder a release gave up on, at most [waitMs], then closes the output and publishes the file as a normal
     * release would. Returns whether the file was confirmed finished. FINALISED needs the encoder's own word (the handoff
     * encoder's [com.baba.callvault.services.recording.handoff.HandoffEncoder.Result], or the recorder's finish line with
     * mux=ok and eos=ok); a file that merely opens after the bound is published as UNFINALISED (never Verified); one that does
     * not open is kept raw (never deleted) as FAILED_RAW_KEPT. Blocks; never call it on the main thread.
     */
    fun completeLateFinish(waitMs: Long = LATE_FINISH_MS): Boolean {
        val finished = completeLateWork(waitMs)
        if (decodeWanted) {
            decodeWanted = false
            // Only a file that exists as a recording is decoded; one kept raw or left to the rescue is not judged here.
            if (lateOutcome != LateOutcome.FAILED_RAW_KEPT && lateOutcome != LateOutcome.INTERRUPTED && lateLevels == null) decodeLevels()
        }
        return finished
    }

    private fun completeLateWork(waitMs: Long): Boolean {
        lateRecorder?.let { return completeLateRecorderFinish(it, waitMs) }
        val encoder = lateEncoder
        if (encoder == null && lateEncoderResult == null) return true
        val ended = try {
            encoder?.join(waitMs)
            encoder?.isAlive != true
        } catch (e: InterruptedException) {
            // Not a finished encoder and not a reason to close its descriptor under it: pass the interrupt on, release the
            // staged file for the cut-off rescue (which waits until it has been quiet) and say so.
            Thread.currentThread().interrupt()
            AppLogger.e(TAG, "The wait for the handoff encoder was interrupted; nothing is closed, the file is left for the rescue worker")
            appContext?.let { ctx -> CallEndLog.record(ctx, SafeLine.of(CallLines.ENG_HANDOFF_WAIT_INTERRUPTED)) }
            lateStaging?.let { LiveStagingFiles.release(it) }
            lateStaging = null
            finishState = FinishState.UNKNOWN
            lateOutcome = LateOutcome.INTERRUPTED
            return false
        }
        // The encoder's own word: a result only exists once it ended; a throw or no result is not a finished file.
        val result = if (ended) runCatching { lateEncoderResult?.get(0, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull() else null
        lateEncoderResult = null
        lateLevels = result?.levels
        val confirmed = result?.confirmed == true
        if (confirmed) {
            AppLogger.i(TAG, "The handoff encoder finished after the call ended; closing and publishing the file now")
        } else {
            AppLogger.e(TAG, "The handoff encoder did not confirm its file (ended=$ended eos=${result?.end?.eosReached} mux=${result?.end?.muxStopOk}); closing the file and checking it")
            val unconfirmed: SafeLine = if (ended) SafeLine.of(CallLines.ENG_HANDOFF_ENDED_UNCONFIRMED) else SafeLine.of(CallLines.ENG_HANDOFF_NOT_FINISHED_AFTER, Arg.seconds(waitMs / 1000))
            appContext?.let { ctx -> CallEndLog.record(ctx, unconfirmed) }
        }
        lateEncoder = null
        takeDroppedTail(waitForDrainMs = 1_000L) // the drain reports just after the encoder's end of file: waited for, bounded
        return publishLate(confirmed)
    }

    /**
     * The recorder's encoder was still finishing at release (its finish line said UNFINALISED or FAILED). Asks for the line every
     * [latePollMsForTest] until it is no longer UNFINALISED for that session, at most [waitMs]; the recorder interrupts its own
     * worker past its stop budget when asked (StopDeadline). Then publishes as [completeLateFinish] says.
     */
    private fun completeLateRecorderFinish(late: LateRecorderFinish, waitMs: Long): Boolean {
        // A monotonic clock that always runs (System.nanoTime), so the bound holds wherever this runs.
        val deadlineNanos = System.nanoTime() + waitMs * 1_000_000L
        var last: String? = late.firstAnswer
        var lost = false
        // A FAILED line is final (round 3, B2-2): nothing to poll for, the probe decides at once.
        while (!late.finalNow && System.nanoTime() < deadlineNanos) {
            // A recorder replaced meanwhile will never write this capture's line (round 3): final at once, the probe decides.
            // Round 4: a momentary null during a reconnect is "no answer", not "replaced"; only a different binder or a dead one is.
            val current = RecorderConnection.service?.asBinder()
            val mine = late.recorder.asBinder()
            if ((current != null && current !== mine) || !mine.isBinderAlive) { lost = true; break }
            // Bounded (round 2, M1): a recorder that is alive but does not answer must not hold this thread past the deadline.
            val answer = com.baba.callvault.integrations.adb.BoundedCall.run(com.baba.callvault.integrations.adb.BoundedName.LATE_FINISH_READ, latePollReadCapMs) {
                com.baba.callvault.server.RecorderDiagnostics.read(late.recorder, appContext?.applicationInfo?.sourceDir)?.plain ?: ""
            }
            when (answer) {
                is com.baba.callvault.integrations.adb.BoundedResult.Done -> last = answer.value
                is com.baba.callvault.integrations.adb.BoundedResult.Threw ->
                    // A dead recorder will say nothing more: the probe decides. Any other throw is "no answer this poll".
                    if (answer.error is android.os.DeadObjectException) { lost = true; break }
                else -> Unit // TimedOut / Busy: no answer this poll
            }
            if (last != null && !RecorderFinish.stillFinishing(last, late.id)) break
            try {
                Thread.sleep(latePollMsForTest)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                AppLogger.e(TAG, "The wait for the recorder's finish was interrupted; the file is left for the rescue worker")
                appContext?.let { ctx -> CallEndLog.record(ctx, SafeLine.of(CallLines.ENG_RECORDER_WAIT_INTERRUPTED)) }
                lateStaging?.let { LiveStagingFiles.release(it) }
                lateStaging = null
                lateRecorder = null
                finishState = FinishState.UNKNOWN
                lateOutcome = LateOutcome.INTERRUPTED
                return false
            }
        }
        lateRecorder = null
        val state = RecorderFinish.afterLate(last, late.id) { false }
        val confirmed = state == FinishState.FINALISED
        if (confirmed) {
            // The levels the recorder measured, re-read with the finished line: the release's read may have come before them.
            lateLevels = CaptureLevels.parse(last)
            lastCaptureThreadDied = lastCaptureThreadDied || com.baba.callvault.server.CaptureFaultLines.threadDiedIn(last) // a thread that died while the tail drained (M2)
            AppLogger.i(TAG, "The recorder finished the file after the call ended; publishing it now")
        } else {
            AppLogger.e(TAG, "The recorder did not confirm its file finished (lost=$lost); checking whether it opens")
            val unconfirmed: SafeLine = if (lost) SafeLine.of(CallLines.ENG_RECORDER_UNCONFIRMED_LOST) else SafeLine.of(CallLines.ENG_RECORDER_UNCONFIRMED_WAITED, Arg.seconds(waitMs / 1000))
            appContext?.let { ctx -> CallEndLog.record(ctx, unconfirmed) }
        }
        return publishLate(confirmed)
    }

    /** Closes the output and publishes a late file, or keeps it raw when it is unconfirmed and does not open. */
    private fun publishLate(confirmed: Boolean): Boolean {
        runCatching { outputPfd?.close() }
        runCatching { takeJournal()?.close() } // unused by this path: the app's journal copy is closed with the output
        // A confirmed encoder wrote its trailer. One that did not may have left a file that does not open: that must not be
        // published as a recording (or counted as one), but it must never be deleted either.
        // The staged file stays registered as live through the check and the move or publish, so the cut-off rescue cannot
        // publish a trailer-less file as "cut off" in the window; it is released afterwards, and not at all if the raw file
        // could not be moved (then no sweep may touch it).
        if (!confirmed && !(lateFileProbe ?: ::probeLateFile)()) {
            val moved = keepRawFile()
            if (moved) lateStaging?.let { LiveStagingFiles.release(it) }
            lateStaging = null
            finishState = FinishState.FAILED_RAW_KEPT
            lateOutcome = LateOutcome.FAILED_RAW_KEPT
            return false
        }
        finalizeStagingIfNeeded()
        lateStaging?.let { LiveStagingFiles.release(it) }
        lateStaging = null
        // Published; FINALISED only on the encoder's own confirmation. A file that merely opens is UNFINALISED (never Verified).
        finishState = if (confirmed) FinishState.FINALISED else FinishState.UNFINALISED
        lateOutcome = LateOutcome.PUBLISHED
        return confirmed
    }

    internal fun setStagingFileForTest(f: File?) { stagingFile = f }
    internal fun setAppContextForTest(c: Context) { appContext = c.applicationContext }

    /** Moves the raw file out of staging; tests replace it. */
    internal var rawFileMover: ((File, File) -> Boolean)? = null

    /** Test hook: pretends the handoff established. */
    internal fun setHandoffRecordingForTest(value: Boolean) { handoffRecordingFlag.set(value) }

    /**
     * The receiver's word that the capture is over for good (rebuild budget spent or rebuild failed) while the call may
     * still be up (review C33). The engine stops saying it is recording and tells the service once; a listener that throws
     * must not cost the rest. Nothing is closed here: the file keeps what was recorded and the call-end release finalises it.
     */
    internal fun handoffCaptureEnded(line: SafeLine) {
        // compareAndSet: told once, and never once a release has begun (a hang-up can invalidate the track first).
        if (!handoffRecordingFlag.compareAndSet(true, false)) return
        helperWatch.captureEnded()
        appContext?.let { ctx -> CallEndLog.record(ctx, SafeLine.of(MiscLines.HO_ENGINE_ENDED, Arg.line(line))) }
        runCatching { onHandoffCaptureEnded?.invoke(line) }
            .onFailure { AppLogger.w(TAG, "The service's capture-ended listener failed: ${it.message}") }
    }

    /** True when [startPipeline] chose the handoff path; drives the [release] teardown branch. */
    private var handoffMode: Boolean = false

    /** This session's handoff capture is a carrier VOICE_CALL one, and the route it began on (null when unreadable), for the stored capture shape (#400). */
    private var handoffVoiceCall: Boolean = false
    @Volatile private var handoffRoute: com.baba.callvault.services.recording.handoff.RouteClass? = null

    /**
     * The token of this call's open handoff takeover (G02-D3 r3): the one the recorder checks on `switchCallSource`, so a switch is only ever asked of the
     * call that is recording. 0 = none: no carrier VOICE_CALL handoff is open on this engine (another source, a daemon or local capture, not started yet,
     * or already released). It is set when the handoff begins and cleared when it is released, so a later call's route can never carry this one's token.
     */
    @Volatile var handoffCallToken: Long = 0L
        private set

    /**
     * The token of THIS call in DIRECT mode (G02-D3 r4): a daemon-direct carrier call has no handoff and so no handoff token, but its composite lives in the recorder, which
     * binds the first non-zero token a call presents and refuses any other (REFUSED_STALE_CALL). One per engine, so one per call; never 0.
     */
    private val directCallToken: Long = com.baba.callvault.services.recording.handoff.TakeoverToken.next(android.os.SystemClock.elapsedRealtime())

    /**
     * The token a route ask carries NOW: the open handoff's when there is one, else this call's direct token; 0 once the call is released, so a released call never
     * presents a token that could be mistaken for a later call's. The recorder answers a token it does not know with REFUSED_STALE_CALL, which the route reads as a refusal.
     */
    val routeCallToken: Long get() = if (released) 0L else handoffCallToken.takeIf { it != 0L } ?: directCallToken

    /** True while an open handoff owns this call's capture: a far-side change then goes through K1 (the segment end), not through the composite directly. */
    val isHandoffCall: Boolean get() = handoffCallToken != 0L && handoffRecordingFlag.get()

    /**
     * The call's route hears every both-sides gate verdict of a takeover here (G02-D3 r4): `true` for the far-only gate after a change of the far source. Set by the service
     * when it starts the route, cleared with it. Called on the relay thread: the listener only records and wakes the route, it never does work.
     */
    @Volatile var routeGateListener: ((com.baba.callvault.services.recording.handoff.GateVerdict, Boolean) -> Unit)? = null

    /** The receiver session of this call's open handoff, for K1's segment end (-1 when there is none). */
    val handoffSessionId: Long get() = handoffSession

    /**
     * True when this session records a Wi-Fi call through the app-call capture (loopback mix + mic)
     * instead of VOICE_CALL (#45). The daemon owns it like any daemon-mode recording.
     */
    var isAppCallMix: Boolean = false
        private set

    /**
     * For an app-call-mix session: whether the far side was heard, read from the daemon at [release].
     * Null when it could not be asked (no daemon) or the session is not a mix.
     */
    var farPartyHeard: Boolean? = null
        private set

    /** What the app expects the daemon to capture with, set when it dispatches the recording. Only for the always-on log. */
    private var daemonExpectsDirect: Boolean = false
    @Volatile private var daemonTookScrcpy = false // the recorder's own path line said scrcpy at release (PIN-2): the verdict says so

    /** The capture path this session took, for the always-on call-end log ([CallEndLog.capturePathName]). */
    fun capturePathName(): String =
        CallEndLog.capturePathName(isAppCallMix, handoffMode, daemonMode, daemonExpectsDirect)

    /** The capture path's word as a typed argument, from the same flags as [capturePathName]; [pathWord] holds the table. */
    private fun capturePathArg(): Arg = pathWord(isAppCallMix, handoffMode, daemonMode, daemonExpectsDirect)

    /** Which capture path this session took, for the verdict. A handoff whose encoder was still writing at release is the late one. */
    fun capturePath(): CapturePath = when {
        isAppCallMix -> CapturePath.VOIP
        handoffMode -> if (isFinishingLate) CapturePath.HANDOFF_LATE else CapturePath.HANDOFF
        daemonMode && daemonExpectsDirect && !daemonTookScrcpy -> CapturePath.DIRECT
        daemonMode -> CapturePath.SCRCPY_DAEMON
        else -> CapturePath.SCRCPY_LOCAL
    }

    /** Whether the container was known to be finished at release. */
    @Volatile var finishState: FinishState = FinishState.UNKNOWN
        private set

    /** The longest run of failed capture reads the recorder reported at release, in ms (BabApps #185); 0 when none or not reported. And whether its health said a capture thread died (C38). */
    @Volatile var lastReadFaultMs: Long = 0L; private set
    @Volatile var lastCaptureThreadDied: Boolean = false; private set

    /** The recorder at release is not the one the call started on (BabApps #210). */
    @Volatile var recorderLostAtRelease: Boolean = false
        private set

    internal fun rememberStartBinderForTest(binder: android.os.IBinder) { startBinder = binder; helperWatch.armDirect() }

    /** BabApps #685, logging only: whether the recorder helper died during this call, and whether resilient recording kept it. */
    val helperWatch = HelperDeathWatch()

    /**
     * The id the recorder gave this call's capture when it accepted the start (round 2, B1-2), read right after the start; null
     * when it could not be read (an older recorder). Only a finish line with this id is this call's.
     */
    @Volatile private var startFinishId: Long? = null

    internal fun setStartFinishIdForTest(id: Long?) { startFinishId = id }

    /**
     * The whole post-call decode, the file open included, runs under one watchdog (round 5, M4): a cloud-backed folder whose
     * provider blocks the open can no longer hold the late step, the foreground "Saving" notice or lateFinishesPending.
     * TIMEOUT MEANING: not measured (the call stays Unverified); the hung thread is left to end on its own.
     */
    internal var decodeWatchdogMsForTest: Long? = null

    /** Test hook: replaces the post-call decode of the file. */
    internal var levelDecoderForTest: (() -> ScrcpyLevelDecode.Outcome)? = null

    /**
     * The file came back with no level record (the scrcpy fallback: daemon or local) and is decoded once after the call, in the
     * late step, off main (§2e). Its record is lossy: "heard" or "no sound" only.
     */
    @Volatile private var decodeWanted = false

    private fun decodeLevels() {
        val bound = decodeWatchdogMsForTest ?: ScrcpyLevelDecode.WATCHDOG_MS
        val outcome = when (val r = com.baba.callvault.integrations.adb.BoundedCall.run(com.baba.callvault.integrations.adb.BoundedName.LEVEL_DECODE, bound) { (levelDecoderForTest ?: ::decodeFile)() }) {
            is com.baba.callvault.integrations.adb.BoundedResult.Done -> r.value
            is com.baba.callvault.integrations.adb.BoundedResult.Threw -> ScrcpyLevelDecode.Outcome(null, false, "the decode failed (${r.error.javaClass.simpleName})", SafeLine.of(CallLines.LV_ENGINE_THREW, Arg.cls(r.error)))
            else -> ScrcpyLevelDecode.Outcome(null, false, "the decode, its file open included, did not end within ${bound / 1000} s", SafeLine.of(CallLines.LV_ENGINE_TIMEOUT, Arg.seconds(bound / 1000)))
        }
        lateLevels = outcome.levels
        appContext?.let { ctx ->
            CallEndLog.record(
                ctx,
                SafeLine.of(
                    CallLines.ENG_LEVELS_DECODED,
                    Arg.line(outcome.noteLine),
                    Arg.line(SafeLine.of(if (outcome.cut) CallLines.ENG_LEVELS_CUT else CallLines.WORD_EMPTY)),
                    Arg.line(SafeLine.of(if (outcome.levels == null) CallLines.ENG_LEVELS_NOT_MEASURED else CallLines.WORD_EMPTY)),
                ),
            )
        }
    }

    private fun decodeFile(): ScrcpyLevelDecode.Outcome = ScrcpyLevelDecode.measure({
        val waiting = waitingRecording
        val uri = currentRecordingUri
        val staged = stagingFile
        val ctx = appContext
        when {
            // The local copy first (round 5): a provider-backed uri is the last resort.
            waiting != null && waiting.exists() -> ScrcpyLevelDecode.openFile(waiting)
            staged != null && staged.exists() -> ScrcpyLevelDecode.openFile(staged)
            ctx != null && uri != null -> ScrcpyLevelDecode.openUri(ctx, uri)
            else -> throw java.io.IOException("no file to decode")
        }
    })

    /** Audio at the end of the call that the handoff drain had to drop (round 2, B1-3), in ms; 0 when none. Read after release. */
    @Volatile var droppedTailMs: Long = 0L
        private set

    internal fun setDroppedTailMsForTest(ms: Long) { droppedTailMs = ms }

    /** The handoff session this engine's capture is (round 3, N2): its dropped tail is the only one it takes. */
    @Volatile private var handoffSession: Long = -1L

    /**
     * Takes this session's dropped tail into [droppedTailMs] and says it once in the always-on log (counts only). Unknown (the
     * drain had not reported) is kept as [HandoffReceiver.DROPPED_TAIL_UNKNOWN], never read as 0.
     */
    private fun takeDroppedTail(waitForDrainMs: Long = 0L) {
        if (handoffSession < 0L) return
        val ms = HandoffReceiver.takeDroppedTailMs(handoffSession, waitForDrainMs)
        if (ms == 0L) return
        if (ms < 0L) {
            if (droppedTailMs == 0L) droppedTailMs = HandoffReceiver.DROPPED_TAIL_UNKNOWN
            appContext?.let { ctx -> CallEndLog.record(ctx, SafeLine.of(CallLines.ENG_TAIL_UNKNOWN)) }
            return
        }
        droppedTailMs = droppedTailMs.coerceAtLeast(0L) + ms
        appContext?.let { ctx -> CallEndLog.record(ctx, SafeLine.of(CallLines.ENG_TAIL_NOT_SAVED, Arg.ms(ms))) }
    }

    /** How long one late-poll read of the recorder may take (round 2, M1). TIMEOUT MEANING: no answer this poll; keep polling. */
    private val latePollReadCapMs = 2_000L

    /** True when neither the daemon nor the handoff carries this recording (local scrcpy over ADB). */
    val isLocalFallback: Boolean
        get() = !daemonMode && !handoffMode

    /** Review C44: whether Pause really stops the audio on this capture path. */
    val supportsPause: Boolean
        get() = isLocalFallback

    /** Test hook: sets the capture mode flags that [startPipeline] sets. */
    internal fun setCaptureModesForTest(daemon: Boolean, handoff: Boolean) {
        daemonMode = daemon
        handoffMode = handoff
    }

    /**
     * Fired at most once per session when the liveness watch finds the daemon's binder dead while a
     * daemon-mode recording is supposed to be live (observed when Developer options is off: the
     * daemon dies within ~200ms of Wireless debugging being turned off, so `startRecording` is
     * dispatched into a corpse and the output file stays empty). Set by the owning service BEFORE
     * [startPipeline] to surface an honest "this call is NOT being recorded" failure.
     */
    var onDaemonLostDuringRecording: (() -> Unit)? = null

    /**
     * Raised once when the daemon was asked to record, is alive, and never started a capture.
     *
     * Distinct from [onDaemonLostDuringRecording] because the cause and the remedy are different: the
     * daemon is fine, the *capture* never began — a codec that would not configure, typically. That
     * failure used to be completely silent (see [CaptureStartCheck]), which is why issue #28's
     * reporter could only say "changing to AAC failed to record the next call" and we could not say
     * why.
     */
    var onCaptureNeverStarted: (() -> Unit)? = null

    /**
     * One-shot, a beat after dispatch: did the capture the daemon accepted actually begin?
     *
     * `startRecording` returns void and does its work afterwards, so a start that throws inside the
     * daemon is invisible at the call site. This asks the one question that settles it. Deliberately
     * quiet unless the answer is unambiguous — see [CaptureStartCheck].
     */
    private val captureStartWatch = Runnable { checkCaptureStarted() }
    private val captureWriteRecheck = Runnable { checkCaptureStarted() }

    /** When the start was dispatched (elapsedRealtime), for the start check's timings. */
    private var captureDispatchedAt = 0L

    /**
     * Also asks whether anything reached THIS call's staged file (review C2, belt-and-braces): "recording" alone
     * cannot tell this call's capture from one the recorder was already running, which is how a refused start once
     * read as STARTED. An empty file is looked at again every [CAPTURE_WRITE_RECHECK_MS] until something is written,
     * and is only a failure after [CaptureStartCheck.NOTHING_WRITTEN_AFTER_MS] (gate review item 4).
     */
    private fun checkCaptureStarted() {
        if (!daemonRecording) return
        val reachable = runCatching {
            RecorderConnection.service?.asBinder()?.pingBinder() == true
        }.getOrDefault(false)
        val recording = runCatching { RecorderConnection.service?.isRecording() == true }.getOrDefault(false)
        val bytes = stagingFile?.let { f -> runCatching { f.length() }.getOrNull() }
        val sinceStart = android.os.SystemClock.elapsedRealtime() - captureDispatchedAt
        val verdict = CaptureStartCheck.verdict(
            daemonReachable = reachable,
            isRecording = recording,
            stopRequested = !daemonRecording,
            bytesWritten = bytes,
            sinceStartMs = sinceStart,
        )
        AppLogger.i(TAG, "Capture start check at ${sinceStart}ms: $verdict (daemon reachable=$reachable, recording=$recording, bytes=${bytes ?: "?"})")
        if (verdict == CaptureStartCheck.Verdict.LOOK_AGAIN) {
            livenessHandler.postDelayed(captureWriteRecheck, CAPTURE_WRITE_RECHECK_MS)
            return
        }
        if (verdict == CaptureStartCheck.Verdict.STARTED && sinceStart > CAPTURE_START_CHECK_MS + CAPTURE_WRITE_RECHECK_MS / 2) {
            appContext?.let { ctx -> CallEndLog.record(ctx, SafeLine.of(CallLines.ENG_CAPTURE_SLOW_START, Arg.ms(sinceStart))) }
        }
        if (verdict == CaptureStartCheck.Verdict.NOTHING_WRITTEN) {
            AppLogger.e(TAG, "The recorder says it is recording, but nothing reached this call's file; this call is not being recorded")
            appContext?.let { ctx -> CallEndLog.record(ctx, SafeLine.of(CallLines.ENG_CAPTURE_EMPTY_FILE, Arg.ms(sinceStart))) }
            onCaptureNeverStarted?.invoke()
            return
        }
        if (verdict.isReportable) {
            AppLogger.e(
                TAG,
                "The daemon is alive but never started a capture. The most likely cause is the " +
                    "selected codec or bit rate refusing to configure on this device — nothing will " +
                    "be recorded for this call.",
            )
            val notRecording: SafeLine = if (bytes == null) {
                SafeLine.of(CallLines.ENG_CAPTURE_NOT_RECORDING_NOBYTES, Arg.ms(sinceStart))
            } else {
                SafeLine.of(CallLines.ENG_CAPTURE_NOT_RECORDING, Arg.ms(sinceStart), Arg.bytes(bytes))
            }
            appContext?.let { ctx -> CallEndLog.record(ctx, notRecording) }
            onCaptureNeverStarted?.invoke()
        }
    }

    /** The recorder binder this recording started on; a different one later means that recorder died (C63). */
    @Volatile private var startBinder: android.os.IBinder? = null

    /** Remembers the binder to compare the poll against; a failure is said, since it silently disables the swap check. */
    private fun rememberStartBinder(service: IRecorderService) {
        helperWatch.armDirect()
        startBinder = runCatching { service.asBinder() }
            .onFailure { AppLogger.w(TAG, "Could not read the recorder binder; a recorder relaunched mid-call will not be noticed by identity (${it.message})") }
            .getOrNull()
    }

    /** #685: at release, the one always-on line on a recorder helper that died during this call (none when it lived). */
    private fun recordHelperDeath(diedNow: Boolean) = helperWatch.finish(pathTemplate(isAppCallMix, handoffMode, daemonMode, daemonExpectsDirect), diedNow)?.let { line -> appContext?.let { CallEndLog.record(it, line) } }

    private val livenessHandler = Handler(Looper.getMainLooper())
    private val livenessWatch = object : Runnable {
        override fun run() {
            if (!daemonRecording) return
            // pingBinder() probes the daemon directly (a failed linkToDeath leaves isConnected stale-true). C63: a recorder relaunched
            // in under a poll interval answers the ping too, so the binder is compared with the start one: another binder, this capture died.
            val current = RecorderConnection.service?.asBinder()
            val answers = runCatching { current?.pingBinder() == true }.getOrDefault(false)
            val lost = VoipDaemonContinuity.recorderLost(startBinder, current, answers)
            if (lost) {
                AppLogger.e(TAG, "Recorder daemon binder died while a recording is live — no audio is being captured")
                helperWatch.noteDeath()
                onDaemonLostDuringRecording?.invoke()
                return // One-shot: the daemon-mode pipeline cannot recover mid-call.
            }
            livenessHandler.postDelayed(this, DAEMON_LIVENESS_POLL_MS)
        }
    }

    /**
     * Whether the recording is currently paused by the user.
     *
     * In [daemonMode] this is a no-op for the pipeline: the daemon writes straight into the output fd,
     * so app-side pause cannot drop packets (acceptable v1 gap — see [setter]). In local mode the audio
     * reader honours this flag to skip writing to the muxer while paused.
     */
    @Volatile
    var isPaused: Boolean = false
        set(value) {
            if (daemonMode && value) {
                // Log once on the transition into a (no-op) paused state in daemon mode.
                AppLogger.w(TAG, "pause not supported in persistent-server mode")
            }
            synchronized(pauseClock) {
                val now = System.nanoTime()
                if (value && !field) pausedSinceNanos = now
                if (!value && field && pausedSinceNanos > 0L) { pausedTotalNanos += now - pausedSinceNanos; pausedSinceNanos = 0L }
            }
            field = value
        }

    /** The user's paused time so far (local scrcpy only): the one span the muxer may take out of the timeline (N2-057). */
    private val pauseClock = Any()
    private var pausedSinceNanos = 0L
    private var pausedTotalNanos = 0L

    private fun pausedNanosSoFar(): Long = synchronized(pauseClock) {
        pausedTotalNanos + if (pausedSinceNanos > 0L) System.nanoTime() - pausedSinceNanos else 0L
    }

    /**
     * Orchestrates the initialization and connection of the entire recording pipeline.
     * @param route     [WifiCallRoute.Route.APP_CALL_MIX] tries the app-call capture first and falls back to
     *                  the usual carrier capture if the daemon refuses it.
     * @param startedAt the time to name the file by; a mid-call switch keeps the first capture's.
     * @return the route actually started.
     * @throws PipelineInitializationException if any step of the initialization fails, with details for user-friendly and technical error reporting.
     */
    fun startPipeline(
        context: Service,
        metadata: RecordingMetadata,
        isCancelled: () -> Boolean = { false },
        route: WifiCallRoute.Route = WifiCallRoute.Route.CALL_SOURCE,
        startedAt: Date? = null,
        carrierWait: CarrierRecorderWait? = null,
    ): WifiCallRoute.Route =
        // The call's stop reaches every bring-up this start runs on this thread (W3-G06 §2.5-2.7): the launcher's wait for the
        // heavy ADB lock and a join of a run in flight end within one slice of a STOP.
        com.baba.callvault.server.BringUpDeadline.withStop(isCancelled) {
            startPipelineUnderStop(context, metadata, isCancelled, route, startedAt, carrierWait)
                // W3-G06 §2.9: a FAST bring-up skipped the USB refresh and the WD release; the service runs them after the start.
                .also { postStartWorkDue = com.baba.callvault.server.CallBringUp.consumeFast() }
        }

    private fun startPipelineUnderStop(
        context: Service,
        metadata: RecordingMetadata,
        isCancelled: () -> Boolean,
        route: WifiCallRoute.Route,
        startedAt: Date?,
        carrierWait: CarrierRecorderWait?,
    ): WifiCallRoute.Route {
        initializationMetadata = metadata
        // The daemon bring-up below can block for tens of seconds while it cold-starts (re-enable WD →
        // mDNS reconnect → relaunch). On this OEM the call frequently ENDS during that window. If we
        // proceed, the daemon's startRecording would fire AFTER the call — turning the mic on with
        // nothing left to stop it (stuck-mic bug). [isCancelled] lets the caller (the service, via its
        // stopRequested flag) signal "the call already ended" so we abort before touching the daemon.
        if (isCancelled()) throw CancellationException("Recording aborted before start (call already ended)")
        val preferences = AppPreferences(context)
        val folderUri = preferences.getRecordingFolderUri()
        // Not a refusal any more (review N5): a call whose folder is not usable is kept in CallVault's own storage
        // and saved into a folder later. The same test as before, at the same point; see the output choice below.
        val folderUsable = SafHelper.isFolderValid(context, folderUri)

        val codecEnum = AudioSettingResolver.codec(preferences.getAudioCodec()).value
        val bitRate = preferences.getAudioBitRate().takeIf { it > 0 } ?: codecEnum.defaultBitRate
        val audioSourceEnum = AudioSettingResolver.source(preferences.getAudioSource(), android.os.Build.VERSION.SDK_INT).value
        // #74: keep each side on its own channel. The user's mono rate travels as is; whoever encodes
        // lifts it to the stereo floor only if it really encodes two channels.
        val recordStereo = preferences.getRecordStereo()

        AppLogger.i(TAG, "Starting recording pipeline: source=${audioSourceEnum.cliKey} codec=${codecEnum.cliKey} bitrate=$bitRate stereo=$recordStereo")

        val nameStamp = startedAt ?: Date()
        currentStartedAt = nameStamp
        val fileName = RecordingFileNameFormatter.formatFileName(context, metadata, codecEnum, startedAt = nameStamp)

        // A usable folder takes exactly today's path. Only when it is not usable, or its file could not be made, is
        // the call kept in CallVault's own storage (review N5); if that fails too, the old refusal stands.
        val safResult = WaitingRecordings.chooseOutput(
            folderUsable,
            inFolder = { folderUri?.let { SafHelper.createAudioFile(context, it, fileName, codecEnum.mimeType) } },
            waiting = {
                val why = if (folderUsable) SafeLine.of(RescueLines.WAITING_WHY_FILE) else WaitingRecordings.folderWhy(SafHelper.folderProblemLine(context, folderUri))
                WaitingRecordings.create(context, folderUri, fileName, codecEnum.mimeType, why, kind = WaitingRecordings.Kind.PHONE_CALL)
            },
        ) ?: if (folderUsable) {
            throw PipelineInitializationException(
                noticeRes = R.string.recording_error_file_creation,
                technicalLogMessage = "Failed to create audio file in SAF storage"
            )
        } else {
            throw PipelineInitializationException(
                noticeRes = R.string.recording_error_folder_missing,
                technicalLogMessage = "Cannot start recording: Selected Output folder is missing, invalid, or we do not have permission to write to it"
            )
        }

        AppLogger.d(TAG, "Created SAF recording file: ${safResult.uri}")

        appContext = context.applicationContext
        currentRecordingUri = safResult.uri
        outputPfd = safResult.descriptor
        journalPfd = safResult.journalFd
        stagingFile = safResult.stagingFile
        pendingFolderUri = safResult.folderUri
        pendingFileName = safResult.fileName
        pendingMimeType = safResult.mimeType
        isWaitingOutput = safResult.waiting

        // Wi-Fi call (#45): the far side is a voice-comm player, so record it the way an app call is
        // recorded. If the daemon refuses, fall through to the normal carrier capture below.
        if (route == WifiCallRoute.Route.APP_CALL_MIX) {
            if (startVoipMixPipeline(context, codecEnum, bitRate, isCancelled)) {
                daemonMode = true
                isAppCallMix = true
                currentCodecEnum = codecEnum
                return WifiCallRoute.Route.APP_CALL_MIX
            }
            AppLogger.w(WifiCallRoute.TAG, "App-call capture refused; recording this call from the call source instead")
        }

        // Resilient recording (Option B) opt-in: when ENABLED and the source can be captured via a Java
        // AudioRecord (voice-call/mic/voice-communication/…), use the handoff pipeline — the daemon hands
        // its live capture to the app, which reads the ring + encodes, so a recording SURVIVES the daemon
        // dying mid-call. Anything else (pref off, or output/playback sources) falls through to the
        // unchanged daemon path below. When the pref is OFF this branch is skipped entirely, so the
        // default recording path is byte-identical to before.
        val appGetsPaused = AppPauseWatch.preferRecorderCapture(context)
        if (appGetsPaused && preferences.isHandoffPersistEnabled()) {
            AppLogger.i(TAG, "Not using resilient recording: this phone has paused CallVault recently, so the recorder process captures")
        }
        if (HandoffPolicy.isUsable(
                enabled = preferences.isHandoffPersistEnabled(),
                sourceSupported = HandoffSource.supportsHandoff(audioSourceEnum.cliKey),
                mode = preferences.getPrivilegedMode(),
                appGetsPaused = appGetsPaused,
                wrapFault = HandoffWrapFault.get(context).active.value,
            ) &&
            startHandoffPipeline(context, audioSourceEnum, codecEnum, bitRate, recordStereo, isCancelled).also { ok ->
                if (!ok) { handoffJournalForFallback?.close(); handoffJournalForFallback = null; handoffCallToken = 0L }
            }
        ) {
            handoffMode = true
            currentCodecEnum = codecEnum
            return WifiCallRoute.Route.CALL_SOURCE
        }

        // CallVault ALWAYS records via the persistent privileged daemon — it is the app's core
        // mechanism, not an option. Hand the SAF output fd to the daemon and let IT own scrcpy + muxing
        // over binder (no ADB at record time). Only if the daemon truly can't be brought up do we fall
        // through to the local ADB path below, so a call is never lost.
        if (startDaemonPipeline(context, audioSourceEnum, codecEnum, bitRate, recordStereo, isCancelled)) {
            daemonMode = true
            currentCodecEnum = codecEnum
            return WifiCallRoute.Route.CALL_SOURCE
        }
        AppLogger.w(TAG, "Persistent daemon unavailable; falling back to local ADB recording path")
        // Shizuku mode: this fallback may connect to what is already reachable but never writes the Wireless debugging
        // switch (audit #11, C72). The no-Wi-Fi rescue (look for a port without writing; adbd's open tcp port) is unaffected.
        val mayWriteSwitch = CallStartAdbPolicy.mayWriteWirelessDebugging(preferences.getPrivilegedMode())
        if (!mayWriteSwitch) AppLogger.i(TAG, "Local ADB fallback in Shizuku mode: connecting without writing Wireless debugging")
        val adbConnected = if (mayWriteSwitch) AdbShell.ensureConnected(context)
        else AdbShell.withoutEnablingWirelessDebugging { AdbShell.ensureConnected(context) }
        if (!adbConnected) {
            // W3-G06 §2.8: here today's code throws. A phone call still off-hook waits for the recorder and starts late instead.
            lateStartAfterWait(context, carrierWait, route, audioSourceEnum, codecEnum, bitRate, recordStereo, isCancelled)
                ?.let { return it }
            throw PipelineInitializationException(
                noticeRes = R.string.recording_error_start_failed,
                technicalLogMessage = "Neither the recorder daemon nor a direct ADB connection is available" +
                    (lastWaitEnd?.let { "; $it" } ?: ""),
            )
        }

        scrcpyAudioMuxer = ScrcpyAudioMuxer(outputPfd!!.fileDescriptor, safResult.displayName, ::pausedNanosSoFar, journal = takeJournalSink(context))

        val launcher = try {
            ScrcpyLauncher.start(context, audioSourceEnum, codecEnum, bitRate)
        } catch (e: Exception) {
            throw PipelineInitializationException(
                noticeRes = R.string.recording_error_start_failed,
                technicalLogMessage = "ScrcpyLauncher.start failed",
                cause = e,
            )
        }
        scrcpyLauncher = launcher

        currentCodecEnum = codecEnum
        scrcpyAudioMuxer?.initialize(currentCodecEnum)

        localStreamEnd = com.baba.callvault.server.StreamEndFact()
        scrcpyClient = ScrcpyClient(
            input = launcher.audioInput,
            expectedCodec = codecEnum,
            listener = object : ScrcpyClient.AudioPacketListener {
                /**
                 * Called once after the 4-byte codec FourCC is verified from the stream header.
                 * We re-initialise the muxer with the confirmed codec in case it differs from our initial assumption.
                 */
                override fun onMetadataReceived(codec: ScrcpyAudioCodec) {
                    AppLogger.d(TAG, "Stream metadata confirmed: codec=${codec.cliKey} fourCC=0x${codec.codecFourCC.toString(16)}")
                    currentCodecEnum = codec
                    scrcpyAudioMuxer?.initialize(codec)
                }

                /** Called for every audio frame received from the pipe. */
                override fun onAudioPacket(packet: ScrcpyClient.AudioPacket) {
                    if (isPaused) return // Drop packets while paused, do not write to muxer
                    scrcpyAudioMuxer?.writePacket(packet, currentCodecEnum)
                }

                /** Called when the stream ends normally (EOF) or with an error. */
                override fun onStreamEnd(error: String?) {
                    localStreamEnd?.ended(error)
                    if (error != null) AppLogger.w(TAG, "Scrcpy-client reported stopping parsing due to an audio stream error: $error")
                    else AppLogger.d(TAG, "Scrcpy-client reported our pipe read stream ended normally (EOF)")
                }
            }
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        audioPipeReadScope = scope
        audioPipeReadJob = scope.launch(Dispatchers.IO) {
            try {
                scrcpyClient?.start()
            } catch (e: Exception) {
                AppLogger.w(TAG, "Audio reader ended: ${e.message}")
            }
        }
        return WifiCallRoute.Route.CALL_SOURCE
    }

    /**
     * startVoipRecording answers before its worker opens the capture; a failed open clears the
     * recorder's "recording" flag. Watched for a moment so a failure can still fall back. A binder
     * error reads as false here, and the caller then stops the capture first.
     */
    private fun voipCaptureConfirmed(service: com.baba.callvault.server.IRecorderService): Boolean {
        val deadline = android.os.SystemClock.elapsedRealtime() + VOIP_START_CONFIRM_MS
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val recording = runCatching { service.isRecording() }.getOrDefault(false)
            if (!recording) return false
            Thread.sleep(VOIP_START_POLL_MS)
        }
        return runCatching { service.isRecording() }.getOrDefault(false)
    }

    /** Empties the staging file before the carrier capture reuses the fd after a failed mix start. */
    private fun rewindOutput() {
        val fd = outputPfd?.fileDescriptor ?: return
        runCatching {
            android.system.Os.ftruncate(fd, 0)
            android.system.Os.lseek(fd, 0, android.system.OsConstants.SEEK_SET)
        }.onFailure { AppLogger.w(TAG, "Could not rewind the output after a failed app-call start: ${it.message}") }
    }

    /**
     * The app-call capture for a Wi-Fi call: the daemon records the voice-comm loopback mix + mic into
     * [outputPfd], exactly as for an app call. Needs the app-call policy armed before the call began.
     *
     * @return false when the daemon is down or refuses; the caller then uses the carrier capture.
     */
    private fun startVoipMixPipeline(
        context: Service,
        codecEnum: ScrcpyAudioCodec,
        bitRate: Int,
        isCancelled: () -> Boolean
    ): Boolean {
        val verdict = bringUpForCall(context, StartPath.APP_CALL_MIX)
        val connected = com.baba.callvault.server.CallBringUp.isUp(verdict.outcome)
        if (isCancelled()) {
            AppLogger.w(TAG, "Call ended before the daemon was ready; aborting app-call capture start")
            runCatching { outputPfd?.close() }
            runCatching { takeJournal()?.close() } // unused by this path: the app's journal copy is closed with the output
            discardStaging()
            throw CancellationException("Recording aborted before start (call ended during daemon cold-start)")
        }
        // W3-G06 §2.4: verified right before the start; one more bring-up at once when the host is gone.
        val service = PathReverify.hostForStart(connected, verdict.host, { RecorderConnection.service }) {
            RecorderBackend.ensureRunning(context).also { up -> CallEndLog.record(context, SafeLine.of(CallLines.ENG_REVERIFY_APP_MIX, Arg.flag(up))) }
        }
        if (service == null) {
            AppLogger.w(WifiCallRoute.TAG, "App-call capture: daemon unavailable (connected=$connected)")
            return false
        }
        if (admitStart(context, StartPath.APP_CALL_MIX)) {
            // No liveness poll runs on this path (the session is already ours and watched elsewhere), so there is
            // no binder to compare against.
            daemonRecording = true
            return true
        }
        claimSession(context)
        val call = runCatching {
            com.baba.callvault.server.RecorderStart.voip(service, codecEnum.cliKey, bitRate, outputPfd, takeJournal()) { CallEndLog.record(context, SafeLine.of(CallLines.CALL_APP_CALL_MIX, Arg.line(it))) }
        }
            .onFailure { AppLogger.w(WifiCallRoute.TAG, "startVoipRecording threw: ${it.message}") }
        val started = call.getOrDefault(false)
        AppLogger.i(WifiCallRoute.TAG, "startVoipRecording -> $started")
        // A plain refusal opened nothing. A binder error is unknown, so it is stopped like a failed open.
        if (!started && call.isSuccess) {
            releaseSession()
            return false
        }
        if (!started || !voipCaptureConfirmed(service)) {
            AppLogger.w(WifiCallRoute.TAG, "App-call capture did not confirm it started; stopping it before the fallback")
            // Idempotent. Closes anything a half-open start left, so it never runs beside the fallback.
            runCatching { service.stopRecording() }
                .onFailure { AppLogger.w(WifiCallRoute.TAG, "stopRecording before the fallback failed: ${it.message}") }
            rewindOutput()
            // Only once the recorder says it stopped: a capture still running stays ours until the call-end release.
            if (runCatching { !service.isRecording() }.getOrDefault(false)) releaseSession()
            return false
        }
        daemonRecording = true
        rememberStartBinder(service)
        livenessHandler.postDelayed(livenessWatch, DAEMON_LIVENESS_POLL_MS)
        captureDispatchedAt = android.os.SystemClock.elapsedRealtime()
        livenessHandler.postDelayed(captureStartWatch, CAPTURE_START_CHECK_MS)
        return true
    }

    /** W3-G06 §2.9: this start's bring-up went FAST, so the service runs [PostStartWork] after it. Read once by the service. */
    @Volatile var postStartWorkDue: Boolean = false
        private set

    /** Reads and clears [postStartWorkDue]. */
    fun consumePostStartWorkDue(): Boolean = postStartWorkDue.also { postStartWorkDue = false }

    /**
     * W3-G06 §2.3 (general M4): one call-path bring-up and its always-on line, so every call says which row it took and how long it
     * waited: `call bring-up: <path> <FAST|BROUGHT_UP|NOT_UP|CANCELLED> in <ms> ms`, plus a dropped dead binder.
     */
    private fun bringUpForCall(context: Context, which: StartPath): com.baba.callvault.server.CallBringUp.Result {
        val t0 = android.os.SystemClock.elapsedRealtime()
        val r = com.baba.callvault.server.CallBringUp.ensure(context)
        val upLine: SafeLine = SafeLine.of(
            if (r.droppedDead) CallLines.ENG_BRING_UP_DEAD_BINDER else CallLines.ENG_BRING_UP,
            CallWords.word(which.word), Arg.code(r.outcome), Arg.ms(android.os.SystemClock.elapsedRealtime() - t0),
        )
        CallEndLog.record(context, upLine)
        return r
    }

    /** The three start paths the bring-up and the admit line name, as the lines have always printed them. */
    private enum class StartPath(val label: String, val word: CallLines, val settleTrigger: SettleTrigger, val settleTriggerAfterWaiting: SettleTrigger) {
        APP_CALL_MIX("app-call mix", CallLines.ENG_PATH_APP_CALL_MIX, SettleTrigger.CALL_START_APP_CALL_MIX, SettleTrigger.CALL_START_APP_CALL_MIX_AFTER_WAITING),
        DAEMON("daemon", CallLines.ENG_PATH_DAEMON, SettleTrigger.CALL_START_DAEMON, SettleTrigger.CALL_START_DAEMON_AFTER_WAITING),
        HANDOFF("handoff", CallLines.ENG_PATH_HANDOFF, SettleTrigger.CALL_START_HANDOFF, SettleTrigger.CALL_START_HANDOFF_AFTER_WAITING),
        ;

        /** Prints as its label, so the recorder-session label `call start, app-call mix` keeps its bytes. */
        override fun toString(): String = label
    }

    /** Why the carrier wait ended with nothing recorded, for the failure's technical line (Q25). */
    private var lastWaitEnd: String? = null

    /**
     * W3-G06 §2.8: the carrier wait, then a late start through today's path order (a Wi-Fi call tries the app-call mix first, then
     * the carrier capture, which may be silent). Null when nothing started: the caller throws today's error (Q25).
     */
    private fun lateStartAfterWait(
        context: Service,
        wait: CarrierRecorderWait?,
        route: WifiCallRoute.Route,
        audioSourceEnum: ScrcpyAudioSource,
        codecEnum: ScrcpyAudioCodec,
        bitRate: Int,
        recordStereo: Boolean,
        isCancelled: () -> Boolean,
    ): WifiCallRoute.Route? {
        if (wait == null) return null
        val outcome = wait.awaitRecorder()
        when (outcome) {
            is CarrierRecorderWait.Outcome.NotEntered -> {
                CallEndLog.decision(context, SafeLine.of(CallLines.ENG_WAIT_NOT_ENTERED, outcome.why))
                return null
            }
            is CarrierRecorderWait.Outcome.Ended -> {
                lastWaitEnd = "the wait ended after ${outcome.waitedMs / 1000} s and ${outcome.attempts} attempts: ${outcome.reason}"
                CallEndLog.decision(context, SafeLine.of(CallLines.ENG_WAIT_ENDED, Arg.seconds(outcome.waitedMs / 1000), Arg.count(outcome.attempts), outcome.why))
                return null
            }
            is CarrierRecorderWait.Outcome.Recovered -> Unit
        }
        val waitedMs = (outcome as CarrierRecorderWait.Outcome.Recovered).sinceStartMs
        if (route == WifiCallRoute.Route.APP_CALL_MIX && startVoipMixPipeline(context, codecEnum, bitRate, isCancelled)) {
            daemonMode = true
            isAppCallMix = true
            currentCodecEnum = codecEnum
            noteLateStart(context, waitedMs, CallLines.ENG_LATE_HOW_APP_MIX)
            return WifiCallRoute.Route.APP_CALL_MIX
        }
        if (route == WifiCallRoute.Route.APP_CALL_MIX) CallEndLog.record(context, SafeLine.of(CallLines.ENG_LATE_CARRIER_WIFI))
        if (startDaemonPipeline(context, audioSourceEnum, codecEnum, bitRate, recordStereo, isCancelled)) {
            daemonMode = true
            currentCodecEnum = codecEnum
            noteLateStart(context, waitedMs, CallLines.ENG_LATE_HOW_DAEMON)
            return WifiCallRoute.Route.CALL_SOURCE
        }
        lastWaitEnd = "the recorder came up after ${waitedMs / 1000} s but the late start was refused"
        CallEndLog.decision(context, SafeLine.of(CallLines.ENG_CARRIER_WAIT_REFUSED, Arg.seconds(waitedMs / 1000)))
        return null
    }

    /** When the recorder came up this far into the call; read at the call's end (the `lateStartMs` fact). */
    @Volatile var lateStartMs: Long = 0L
        private set

    private fun noteLateStart(context: Context, waitedMs: Long, how: CallLines) {
        lateStartMs = waitedMs
        CallEndLog.record(context, SafeLine.of(CallLines.ENG_LATE_START, Arg.seconds(waitedMs / 1000), CallWords.word(how)))
    }

    /**
     * A running daemon was left alone because it is recording the call in progress and its binder did not come back.
     * Nothing else may capture this call: no local ADB path and no handoff (a second voice capture drops the user's own
     * side). Aborts the start (nothing to record here), loudly.
     */
    private fun abortIfDaemonSpared(context: Context, connected: Boolean) {
        if (connected || !RecorderBackend.recordingDaemonSpared(context)) return
        AppLogger.e(TAG, "A recorder daemon is already recording this call and cannot be reached; NOT starting a second capture " +
            "(no local fallback, no handoff). The daemon's own recording is the call's recording")
        runCatching { outputPfd?.close() }
        runCatching { takeJournal()?.close() } // unused by this path: the app's journal copy is closed with the output
        discardStaging()
        // Not a failure and not a cancellation: the daemon's own recording is the call's recording. The service stands
        // down without an error notice, as for a session kept after an app kill (Q25).
        throw OrphanSessionKeptException("A recorder daemon already records this call and cannot be reached; not starting a second capture")
    }

    /**
     * Persistent-server pipeline: ensure the privileged daemon is running (which also turns Wireless
     * debugging back OFF once connected), then hand it the already-opened SAF output fd + resolved
     * source/codec/bitRate. The daemon owns scrcpy + muxing into [outputPfd]; the engine creates NO
     * local muxer/launcher/client/scope in this mode.
     *
     * @return true if the daemon accepted the recording; false if the daemon is UNAVAILABLE (caller
     *         falls back to the local ADB path) — this never throws, so the fallback can run.
     */
    private fun startDaemonPipeline(
        context: Service,
        audioSourceEnum: ScrcpyAudioSource,
        codecEnum: ScrcpyAudioCodec,
        bitRate: Int,
        recordStereo: Boolean,
        isCancelled: () -> Boolean
    ): Boolean {
        AppLogger.i(TAG, "Ensuring recorder daemon is running")
        val verdict = bringUpForCall(context, StartPath.DAEMON)
        val connected = com.baba.callvault.server.CallBringUp.isUp(verdict.outcome)
        abortIfDaemonSpared(context, connected)
        // ensureServerRunning can block for tens of seconds cold-starting the daemon; the call may have
        // ENDED in the meantime. Abort BEFORE startRecording so we never start capture after the call
        // (the stuck-mic bug). Throw (not return false) so the caller does NOT fall back to the local
        // ADB path — there is nothing to record. Close the SAF fd we opened so it isn't leaked.
        if (isCancelled()) {
            AppLogger.w(TAG, "Call ended before the daemon was ready; aborting start so the mic stays off")
            runCatching { outputPfd?.close() }
            runCatching { takeJournal()?.close() } // unused by this path: the app's journal copy is closed with the output
            discardStaging()
            throw CancellationException("Recording aborted before start (call ended during daemon cold-start)")
        }
        if (com.baba.callvault.server.DebugFaults.current().has(com.baba.callvault.server.DebugFaults.Fault.BRINGUP_HOST_DIES_AT_START)) {
            // Run E4: the host goes away between the bring-up and the start.
            RecorderConnection.forceClear(com.baba.callvault.server.DropReasons.debugFaultHostDies())
        }
        // W3-G06 §2.4 (NH1): the host is verified right before the start. A host that died (or was replaced) since the bring-up gets
        // one more bring-up at once, then the start runs on the new host. Today the start threw DeadObject and went to the fallback.
        val service = PathReverify.hostForStart(connected, verdict.host, { RecorderConnection.service }) {
            RecorderBackend.ensureRunning(context).also { up -> CallEndLog.record(context, SafeLine.of(CallLines.ENG_REVERIFY_DAEMON, Arg.flag(up))) }
        }
        if (service == null) {
            AppLogger.w(TAG, "Recorder daemon unavailable (connected=$connected)")
            return false
        }
        if (admitStart(context, StartPath.DAEMON)) {
            // Our own capture for this call is still running (item 6): it is the recording.
            daemonRecording = true
            rememberStartBinder(service)
            livenessHandler.postDelayed(livenessWatch, DAEMON_LIVENESS_POLL_MS)
            return true
        }
        claimSession(context)
        return try {
            DaemonStereo.request(service, recordStereo) { AppLogger.w(TAG, it) }
            com.baba.callvault.server.RecorderStart.recording(
                service, audioSourceEnum.cliKey, codecEnum.cliKey, bitRate, outputPfd, takeJournal(),
            ) { CallEndLog.record(context, SafeLine.of(CallLines.CALL_PHONE_CALL, Arg.line(it))) }
            daemonRecording = true
            // The recorder says this capture's id as soon as it accepts the start (round 2, B1-2). One cheap read; null from an
            // older recorder (then the "newer than last" rule applies at release).
            startFinishId = RecorderFinish.startedId(runCatching { com.baba.callvault.server.RecorderDiagnostics.read(service, context.applicationInfo?.sourceDir)?.plain }.getOrNull())
            // Name the path the daemon is expected to take (a VOICE_CALL/AAC recording goes direct, not through scrcpy). The daemon's own
            // line on the path it took never reaches this file: it runs in its own process, where AppLogger has no context.
            daemonExpectsDirect = DirectAudioRecorderSession.supports(audioSourceEnum, codecEnum)
            val expectedPath = if (daemonExpectsDirect) "direct AudioRecord" else "scrcpy"
            AppLogger.i(TAG, "Daemon startRecording dispatched; it owns capture + muxing from here (expected path: $expectedPath — the daemon falls back to scrcpy if the direct path cannot start)")
            // A successful dispatch only proves the binder was alive at that instant — watch it so a
            // daemon that dies moments later surfaces as a failure instead of a silent empty file.
            rememberStartBinder(service)
            livenessHandler.postDelayed(livenessWatch, DAEMON_LIVENESS_POLL_MS)
            // And separately: did a capture actually BEGIN? The liveness watch above only asks
            // whether the daemon is alive, and a daemon whose encoder refused to configure is very
            // much alive while recording nothing at all.
            captureDispatchedAt = android.os.SystemClock.elapsedRealtime()
            livenessHandler.postDelayed(captureStartWatch, CAPTURE_START_CHECK_MS)
            true
        } catch (e: Exception) {
            AppLogger.w(TAG, "Daemon startRecording failed; will fall back to local path: ${e.message}", e)
            releaseSession()
            false
        }
    }

    /**
     * Resilient-recording pipeline (Option B): ensure the daemon is up, register the app-side output
     * target ([outputPfd] + the user's codec), then ask the daemon to create the privileged AudioRecord
     * and hand its live `IAudioRecord` + cblk to the app. The app (via [HandoffReceiver]) reads the ring
     * and encodes into [outputPfd] — so the daemon may then die WITHOUT stopping the recording.
     *
     * The push delivery runs synchronously inside `startHandoff`, so by the time it returns the app has
     * received the handoff; [HandoffReceiver.isLive] confirms capture actually started.
     *
     * @return true if the handoff established (capture is live); false → the caller falls back to the
     *         daemon path so a call is never lost. Never throws except the pre-start cancellation.
     */
    private fun startHandoffPipeline(
        context: Service,
        audioSourceEnum: ScrcpyAudioSource,
        codecEnum: ScrcpyAudioCodec,
        bitRate: Int,
        recordStereo: Boolean,
        isCancelled: () -> Boolean
    ): Boolean {
        AppLogger.i(TAG, "Ensuring recorder daemon is running (handoff)")
        val t0 = System.currentTimeMillis()
        val verdict = bringUpForCall(context, StartPath.HANDOFF)
        val connected = com.baba.callvault.server.CallBringUp.isUp(verdict.outcome)
        AppLogger.i(TAG, "Handoff: ensureServerRunning=$connected in ${System.currentTimeMillis() - t0}ms")
        abortIfDaemonSpared(context, connected)
        // Same cold-start abort as the daemon path: if the call ended while the daemon was coming up,
        // abort before creating any capture so the mic never turns on after the call (stuck-mic bug).
        if (isCancelled()) {
            AppLogger.w(TAG, "Call ended before the daemon was ready; aborting handoff start")
            runCatching { outputPfd?.close() }
            runCatching { takeJournal()?.close() } // unused by this path: the app's journal copy is closed with the output
            discardStaging()
            throw CancellationException("Recording aborted before start (call ended during daemon cold-start)")
        }
        // W3-G06 §2.4: verified right before the start; one more bring-up at once when the host is gone.
        val service = PathReverify.hostForStart(connected, verdict.host, { RecorderConnection.service }) {
            RecorderBackend.ensureRunning(context).also { up -> CallEndLog.record(context, SafeLine.of(CallLines.ENG_REVERIFY_HANDOFF, Arg.flag(up))) }
        }
        if (service == null) {
            AppLogger.w(TAG, "Handoff: recorder daemon unavailable (connected=$connected)")
            return false
        }
        // A leftover session's VOICE_CALL capture beside a new one drops the user's own side (Q39): settle it first.
        if (admitStart(context, StartPath.HANDOFF)) {
            // Item 6, a conscious choice: our own capture for this call is running. A handoff capture beside it would
            // be a second voice capture (Q39), so no handoff; the daemon path below keeps the running one.
            AppLogger.i(TAG, "Handoff: this call's own capture is still running in the recorder; not opening a second one")
            return false
        }
        val outFd = outputPfd?.fileDescriptor
            ?: run { AppLogger.w(TAG, "Handoff: no output fd; falling back"); return false }

        // voice-call is captured STEREO (uplink L / downlink R) then downmixed to mono; mono sources stay
        // mono. The file is mono unless the user asked to keep the sides apart (#74) — then the encoder
        // keeps L/R at the stereo floor, or still records mono when it cannot.
        val preferredChannels = if (audioSourceEnum == ScrcpyAudioSource.VOICE_CALL) 2 else 1
        // The journal goes to the handoff encoder (app-side). If this path then falls back, the sink is closed and the fallback runs
        // without a journal (its raw would go to the parser repair, raw kept).
        val handoffJournal = takeJournalSink(context)
        handoffJournalForFallback = handoffJournal
        // #400: a SOURCE end of this capture may be taken over by a new recorder-side capture (carrier VOICE_CALL only: the same
        // recorder, so the platform's own restore rules apply to it). Null for every other source: today's end, byte for byte.
        val takeoverHooks = if (audioSourceEnum == ScrcpyAudioSource.VOICE_CALL) {
            com.baba.callvault.services.recording.handoff.EngineTakeoverHooks.build(
                context, service, audioSourceEnum.cliKey,
                resilientAvailable = { com.baba.callvault.data.ModeCapability.RESILIENT_RECORDING.isAvailable(com.baba.callvault.data.AppPreferences(context).getPrivilegedMode(), android.os.Build.VERSION.SDK_INT) },
                part1Route = { handoffRoute },
                onGate = { verdict, farOnly -> routeGateListener?.invoke(verdict, farOnly) },
            ) { line ->
                CallEndLog.record(context, line)
            }
        } else null

        HandoffReceiver.begin(
            HandoffReceiver.Target(
                outputFd = outFd,
                mime = codecEnum.mimeType,
                muxerFormat = codecEnum.outputFormat,
                bitRate = bitRate,
                downmixToMono = !recordStereo,
                journal = handoffJournal,
                captureSessionId = captureSessionId,
                preferCandidate = HandoffWrapFault.get(context)::prefers,
                reportWrap = HandoffWrapFault.get(context)::report,
            ),
            stagingFile = stagingFile,
            direct = if (stagingFile == null && !isWaitingOutput) {
                val uri = currentRecordingUri
                val name = pendingFileName
                if (uri != null && name != null) HandoffReceiver.DirectOutput(uri, name, System.currentTimeMillis()) else null
            } else null,
            // How the receiver rebuilds a capture the platform tore down mid-call. It asks for exactly
            // what was asked for originally, so the replacement matches the recording already in
            // progress; the daemon releases the dead track before creating the new one.
            requestRearm = {
                runCatching {
                    RecorderConnection.service?.startHandoff(
                        audioSourceEnum.cliKey, HANDOFF_SAMPLE_RATE, preferredChannels
                    ) == true
                }.onFailure { AppLogger.w(TAG, "re-arm request failed: ${it.message}") }
                    .getOrDefault(false)
            },
            onEvent = { line -> appContext?.let { com.baba.callvault.integrations.adb.TransportTimeline.event(it, line) } },
            onSnapshot = { label -> appContext?.let { com.baba.callvault.system.diagnostics.MicOpDiagnostics.snapshotAsync(it, label) } },
            onCaptureEnded = { line -> handoffCaptureEnded(line) },
            callUp = { appContext?.let { CallActivity.deviceCallStillUp(it) } },
            retryCallUp = { appContext?.let { CallActivity.retryCallActive(it) } },
            takeover = takeoverHooks,
        )
        handoffVoiceCall = audioSourceEnum == ScrcpyAudioSource.VOICE_CALL
        handoffCallToken = takeoverHooks?.token ?: 0L
        handoffRoute = if (handoffVoiceCall) com.baba.callvault.services.recording.handoff.EngineTakeoverHooks.routeClassNow(context) else null
        handoffSession = HandoffReceiver.currentSession
        AppLogger.i(TAG, "Handoff: calling daemon startHandoff(${audioSourceEnum.cliKey}, $HANDOFF_SAMPLE_RATE, $preferredChannels)")
        val t1 = System.currentTimeMillis()
        val delivered = try {
            service.startHandoff(audioSourceEnum.cliKey, HANDOFF_SAMPLE_RATE, preferredChannels)
                .also { AppLogger.i(TAG, "Handoff: startHandoff returned $it in ${System.currentTimeMillis() - t1}ms") }
        } catch (e: Exception) {
            // The daemon can die AFTER it has already pushed the handoff and the app started capturing,
            // but BEFORE this reply returns (DeadObjectException) — precisely the scenario this feature
            // exists to survive. So the binder reply is NOT authoritative; HandoffReceiver.isLive is.
            AppLogger.w(TAG, "Handoff: startHandoff reply failed (${e.message}); checking isLive")
            false
        }
        // isLive is the single source of truth: if the app-side capture actually started, the recording
        // is live regardless of whether the binder reply made it back. Never abort or fall back in that
        // case — doing so would orphan the running capture AND hand the same fd to a second (daemon) writer.
        if (HandoffReceiver.isLive) {
            handoffRecordingFlag.set(true)
            helperWatch.armHandoff(runCatching { service.asBinder() }.getOrNull())
            AppLogger.i(TAG, "Handoff established (delivered=$delivered); app now owns capture (survives daemon death)")
            return true
        }
        AppLogger.w(TAG, "Handoff did not establish (delivered=$delivered); releasing + falling back to daemon path")
        HandoffReceiver.abort()
        handoffCallToken = 0L // not established: the fallback path's call has no handoff token
        runCatching { service.stopHandoff() }
        return false
    }

    /**
     * Reads the recorder's composite records for this call (`composite_trace`, bounded, off the main thread: release runs on the finish worker) and keeps them under this capture session.
     * [withGaps]: in direct mode the composite covers the whole file, so its GAP records are the file's own `callvault.gaps[]` (a handoff call's come from its relay). A dump that is
     * unreadable or empty changes nothing: the lines it would have made are simply absent, and the summary says UNKNOWN for what it could not read.
     */
    private fun readCompositeRecords(service: IRecorderService, withGaps: Boolean): Boolean {
        // A build without the feature asks the recorder for nothing of it: a release call end costs exactly what it did in 2.5.1.
        if (!com.baba.callvault.services.recording.callswitch.CallSwitchEnable.isOn()) return false
        val dump = (com.baba.callvault.integrations.adb.BoundedCall.run(com.baba.callvault.integrations.adb.BoundedName.TAKEOVER_TRACE, COMPOSITE_TRACE_READ_MS) {
            service.diagnosticDump(com.baba.callvault.server.CompositeTrace.DUMP_KEY, null)
        } as? com.baba.callvault.integrations.adb.BoundedResult.Done)?.value
        if (dump.isNullOrBlank()) return false
        com.baba.callvault.data.health.CapturedCompositeTrace.publish(captureSessionId, dump)
        return withGaps && com.baba.callvault.services.recording.callswitch.CompositeTraceLines.gaps(dump).takeIf { it.isNotEmpty() }
            ?.also { com.baba.callvault.data.health.CapturedGaps.publish(captureSessionId, it) } != null
    }

    /**
     * Safely releases all held resources in the correct order.
     * Everything is wrapped in runCatching to ignore any exceptions and continue the cleanup.
     *
     * In [daemonMode] (CallVault Plan 5) the daemon owns scrcpy + muxing, so release only asks the daemon
     * to stop and closes the local fd handle; the local muxer/launcher/client/scope were never created so
     * their teardown is skipped. The metadata/call-log finalize done by [RecordingForegroundService] after
     * release() is unaffected (it reads [initializationMetadata]/[currentRecordingUri]/[currentCodecEnum],
     * none of which release() clears).
     *
     * Local mode (flag off) is unchanged:
     * 1. Stops the ScrcpyLauncher (closes ADB shell and audio streams), which gives scrcpy-server
     *    a grace period to write its final audio bytes before closing the pipe from the sender side.
     * 2. Waits for the local reading coroutine to reach EOF and finish parsing the late bytes.
     * 3. Cancels the active reading coroutine and scrcpy client as a fallback.
     * 4. Closes the muxer and output file descriptor to finalize the container header.
     *
     * @param discard close the capture but publish nothing: the staged file is deleted. Used when a
     *                Wi-Fi call switches capture mid-call (#45). Not [cancel], which publishes first.
     *                If the capture did not stop cleanly, nothing is closed, published or deleted and
     *                the engine stays usable: the caller keeps it as the session, and the call-end
     *                release asks again and finalises one complete file.
     * @return whether the capture is known to have stopped. After a full release, later calls do nothing.
     */
    fun release(discard: Boolean = false): Boolean {
        if (released) return true
        released = true
        lastReadFaultMs = 0L; lastCaptureThreadDied = false // this call's own, never a left-over (review i7-b1 HIGH)
        AppLogger.i(TAG, "Releasing session resources and recording pipeline...")
        livenessHandler.removeCallbacks(livenessWatch)
        livenessHandler.removeCallbacks(captureStartWatch)
        livenessHandler.removeCallbacks(captureWriteRecheck)

        if (handoffMode) {
            // #278 (G12-A1 round 2 L1): every capture path says its route at release. The handoff is the app's own capture of
            // the daemon's held track; the recorder writes no path line for it.
            appContext?.let { ctx -> CallEndLog.record(ctx, SafeLine.of(CallLines.ENG_ROUTE_HANDOFF, capturePathArg())) }
            recordHelperDeath(diedNow = false)
            // Resilient-recording teardown: stop() flips the drain flag and BLOCKS until the app-side
            // encoder finalises the container trailer into outputPfd; only then close our fd handle. Then
            // best-effort ask the daemon to release its held track (ignored if the daemon already died —
            // which is exactly the case this path exists to survive).
            // Before the wait: an end the receiver reports while stop() is waiting is the hang-up, not an early end.
            handoffRecordingFlag.set(false)
            handoffCallToken = 0L
            val stopResult = runCatching { HandoffReceiver.stop(handoffStopJoinMs) }
                .onFailure { AppLogger.w(TAG, "Handoff stop error during release: ${it.message}") }
            // A probe before K1 leaves records (the far players' class). A call that took K1 printed them with its takeover trace already: not read twice.
            if (handoffVoiceCall && !HandoffReceiver.takeoverWasTried(handoffSession)) {
                RecorderConnection.service?.let { svc -> runCatching { readCompositeRecords(svc, withGaps = false) } }
            }
            droppedTailMs = 0L
            takeDroppedTail()
            val finalised = stopResult.getOrDefault(false) && !HandoffReceiver.isLive
            // A stop that threw says nothing about the encoder: ask whether it is still writing (N2-056).
            val stopFailed = stopResult.isFailure
            val aliveAfterThrow = if (stopFailed) HandoffReceiver.encoderThreadIfAlive() else null
            // The encoder's own word on the file (§2b, brief correction 3): only a confirmed result is FINALISED.
            val finishedResult = if (finalised) HandoffReceiver.takeFinishedResult() else null
            // The shape this carrier VOICE_CALL capture measured, for the next call's continuation (design §3.5a): one apply() on this finish path.
            if (handoffVoiceCall && finishedResult != null) {
                appContext?.let { com.baba.callvault.services.recording.handoff.CaptureShapeStore.noteFinish(it, finishedResult.shape, handoffRoute, System.currentTimeMillis()) }
            }
            var daemonStopped = true
            // Say which of the two happened. `service?.stopHandoff()` on a null binder is a silent
            // no-op that runCatching then reports as success, so "the daemon released its microphone"
            // and "there was nobody to ask" produced identical logs — and the daemon is precisely the
            // process that would still be holding the mic. A user reported exactly that shape on 1.5.8
            // (shell process live with the microphone on after a carrier call) and the logs could not
            // tell the two apart.
            val daemon = RecorderConnection.service
            if (daemon == null) {
                AppLogger.w(TAG, "No daemon binder at release: its handoff AudioRecord was never asked to stop")
            } else {
                daemonStopped = runCatching { daemon.stopHandoff() }
                    .onSuccess { AppLogger.i(TAG, "Asked the daemon to release its handoff capture") }
                    .onFailure { AppLogger.w(TAG, "Daemon stopHandoff failed during release: ${it.message}") }
                    .isSuccess
            }
            val plan = HandoffStopPlan.of(finalised, discard, daemonStopped, stopFailed = stopFailed, encoderAlive = aliveAfterThrow != null)
            // A container is known finished only when the encoder confirmed it (EOS reached, trailer written); one still writing is
            // finished (or not) by the late finish; no result at all (no encoder ran, or it threw) is not known.
            finishState = when {
                finishedResult?.confirmed == true -> FinishState.FINALISED
                finishedResult != null || !finalised -> FinishState.UNFINALISED
                else -> FinishState.UNKNOWN
            }
            lateLevels = null
            if (plan == HandoffStopPlan.Action.KEEP_FOR_CALL_END) {
                // The capture may still be writing and the call-end release asks again: it is still recording as far as the
                // notices and isCurrentlyRecording go (cleared above only for the wait).
                handoffRecordingFlag.set(true)
                return keepForCallEnd()
            }
            if (plan == HandoffStopPlan.Action.WAIT_FOR_ENCODER) {
                // Review C110: the encoder is still writing into this descriptor. Closing it, or publishing a copy now,
                // would publish a file without its tail and trailer, and an unclosed descriptor would be closed by the
                // finalizer mid-write. The call end does not wait: the caller finishes the file in the background with
                // [completeLateFinish] and then runs the ordinary after-call steps on it.
                lateEncoder = HandoffReceiver.takeLateEncoder() ?: aliveAfterThrow
                lateEncoderResult = HandoffReceiver.takeLateResult() ?: if (aliveAfterThrow != null) HandoffReceiver.encoderResultTask() else null
                AppLogger.e(TAG, "Handoff encoder had not finished at release; it keeps the file open and it is published when it is done")
                appContext?.let { ctx -> CallEndLog.record(ctx, SafeLine.of(CallLines.ENG_HANDOFF_NOT_FINISHED_AT_END)) }
                lateStaging = stagingFile?.takeIf { !isWaitingOutput }?.also { LiveStagingFiles.register(it) }
                releaseSession()
                return true
            }
            if (!discard && finishedResult != null && !finishedResult.confirmed) {
                // The encoder ended but did not confirm its file (no EOS, or the muxer stop threw): the file may not open. It is
                // checked off the main thread by the late finish, which publishes it as UNFINALISED or keeps it raw.
                lateEncoderResult = java.util.concurrent.CompletableFuture.completedFuture(finishedResult)
                lateStaging = stagingFile?.takeIf { !isWaitingOutput }?.also { LiveStagingFiles.register(it) }
                releaseSession()
                return true
            }
            runCatching { outputPfd?.close() }
            runCatching { takeJournal()?.close() } // unused by this path: the app's journal copy is closed with the output
            return finishRelease(discard)
        }

        if (daemonMode) {
            // Ask the daemon to stop + finalise the container, then close our local fd handle. The local
            // muxer/launcher/client/scope do not exist in this mode, so there is nothing else to tear down.
            val daemon = RecorderConnection.service
            // The recorder at release must be the one the call started on: a recorder relaunched in the last moments answers
            // the ping too, and its empty session would be read as a clean stop (BabApps #210).
            recorderLostAtRelease = run {
                val current = daemon?.asBinder()
                // Bounded: a recorder that does not answer the ping is not alive for this call, and the release never waits on it for long.
                // Only an EXPLICIT answer says the recorder is gone: a false ping, a dead binder, no binder, or another binder than the one
                // the call started on. TimedOut, Busy, no value and a throw are UNKNOWN: a slow ping on a live recorder must never turn a
                // good file into "the recorder stopped" (the stop that follows is the stronger evidence).
                val ping = if (current == null) null else com.baba.callvault.integrations.adb.BoundedCall.run(com.baba.callvault.integrations.adb.BoundedName.RELEASE_PING, RELEASE_PING_CAP_MS) {
                    current.pingBinder()
                }
                val explicitlyNotAlive = (ping as? com.baba.callvault.integrations.adb.BoundedResult.Done)?.value == false ||
                    (current != null && runCatching { current.isBinderAlive }.getOrDefault(true) == false)
                VoipDaemonContinuity.recorderLost(startBinder, current, pingAlive = !explicitlyNotAlive)
            }
            recordHelperDeath(diedNow = recorderLostAtRelease)
            var stopped = false
            var lastDiagnostics: String? = null
            if (daemon == null) {
                AppLogger.w(TAG, "No daemon binder at release: its recording was never asked to stop")
            } else {
                stopped = runCatching { daemon.stopRecording() }
                    .onFailure { AppLogger.w(TAG, "Daemon stopRecording failed during release: ${it.message}") }
                    .isSuccess
                // stopRecording waits only so long for the teardown; ask whether it is really over. This says the capture was told
                // to stop, not that the file is finished: that is the finish line's job, below (BabApps #432, correction 3).
                stopped = stopped && runCatching { !daemon.isRecording() }.getOrDefault(false)
                // Ask what the capture noticed about itself, and write it to the APP's log — the
                // daemon's own log reaches a report only via logcat, which exists only if debug
                // logging was already on when the call happened (issue #28b). An older daemon has no
                // such method, hence the guard; empty is the normal, healthy answer.
                val answer = runCatching { com.baba.callvault.server.RecorderDiagnostics.read(daemon, appContext?.applicationInfo?.sourceDir) }.getOrNull()
                val diagnostics = answer?.plain; CaptureEvidence.tell(appContext, answer?.lines)
                lastDiagnostics = diagnostics; daemonTookScrcpy = RouteRead.tookScrcpy(diagnostics)
                // The loudness the direct capture measured (review N28) rides on the same answer; an older
                // recorder sends none, which the call end reads as "not measured", never as silence.
                if (isAppCallMix) mixSpeakerLevels = CaptureLevels.parse(diagnostics)
                else CaptureLevels.parse(diagnostics)?.let { CapturedCaptureLevels.publish(captureSessionId, it) }
                // The speaker turns of THIS call, read now, while the recorder is still the one the call started on: asked later, a
                // recorder that has since begun the next call would answer with that call's turns (N2-050).
                if (!recorderLostAtRelease) {
                    runCatching { daemon.speakerTurns().orEmpty() }.onFailure { speakerReadFailed = true }.getOrDefault("")
                        .takeIf { it.isNotBlank() }
                        ?.let { CapturedSpeakerTurns.publish(captureSessionId, it) }
                    // The composite's own records of THIS call (direct mode, G02-D3 r4): read now for the same reason, kept for the route's end lines, and its gaps go to the details file.
                    if (!isAppCallMix) DirectGapsCallEnd.record(appContext, diagnostics, readCompositeRecords(daemon, withGaps = true), captureSessionId)
                }
                diagnostics
                    ?.let { CaptureLevels.strip(it) }
                    ?.takeIf { it.isNotBlank() }
                    ?.let { AppLogger.w(TAG, "Capture health for the recording just ended: $it") }
                lastReadFaultMs = com.baba.callvault.server.ReadFaultFacts.verdictMs(diagnostics)
                lastCaptureThreadDied = com.baba.callvault.server.CaptureFaultLines.threadDiedIn(diagnostics)
                // Asked after stopRecording, as the app-call path does: the session measured it.
                if (isAppCallMix) {
                    farPartyHeard = runCatching { daemon.voipFarPartyHeard() }.getOrNull()
                }
            }
            // #278 (G12-A1, design §2.3): what the recorder actually took, from its own line, next to what was asked for. No
            // binder or no answer reads "unknown (no answer)", never a path.
            appContext?.let { ctx -> CallEndLog.record(ctx, SafeLine.of(CallLines.ENG_ROUTE_RECORDER, capturePathArg(), RouteRead.arg(lastDiagnostics))) }
            // The recorder's own finish line (BabApps #432, §2c): FINALISED only with mux=ok and eos=ok for this session; no line
            // (an older recorder, or no answer) is UNKNOWN; a file still being finished is waited for off the main thread.
            // Only this call's own line (round 2, B1-2): the id read at the start, or, from an older recorder, a line newer than any
            // read before from this recorder. Anything else is UNKNOWN, never the previous call's FINALISED.
            val finish = RecorderFinish.atRelease(lastDiagnostics, startFinishId, RecorderFinish.sharedMemo, daemon?.asBinder())
            if (discard && (!stopped || finish.waitLate)) return keepForCallEnd()
            finishState = finish.state
            lateLevels = null
            // No level record came back (the recorder fell back to scrcpy, or an older recorder): decode the file after the call.
            decodeWanted = !discard && !isAppCallMix && !finish.neverStarted && CaptureLevels.parse(lastDiagnostics) == null
            if (finish.neverStarted) {
                appContext?.let { ctx -> CallEndLog.record(ctx, SafeLine.of(CallLines.ENG_RECORDER_NEVER_STARTED)) }
            }
            if (finish.waitLate && finish.id != null && daemon != null) {
                lateRecorder = LateRecorderFinish(finish.id, daemon, finish.finalNow, lastDiagnostics)
                AppLogger.w(TAG, "The recorder was still finishing the file at release; it is published when it is done")
                appContext?.let { ctx -> CallEndLog.record(ctx, SafeLine.of(CallLines.ENG_RECORDER_STILL_FINISHING)) }
                lateStaging = stagingFile?.takeIf { !isWaitingOutput }?.also { LiveStagingFiles.register(it) }
                daemonRecording = false
                startBinder = null
                releaseSession()
                return true
            }
            runCatching { outputPfd?.close() }
            runCatching { takeJournal()?.close() } // unused by this path: the app's journal copy is closed with the output
            daemonRecording = false
            startBinder = null
            return finishRelease(discard)
        }

        localStreamEnd?.stopping()
        val launcherStopped = runCatching { scrcpyLauncher?.stop() }.isSuccess
        if (discard && !launcherStopped) return keepForCallEnd()
        scrcpyLauncher = null

        runCatching {
            runBlocking {
                withTimeoutOrNull(2000L) {
                    audioPipeReadJob?.join()
                }
            }
        }

        runCatching { scrcpyClient?.stop() }
        runCatching { audioPipeReadScope?.cancel() }
        val localMuxer = scrcpyAudioMuxer
        runCatching { localMuxer?.close() }
        lateLevels = null
        // The local scrcpy path measures nothing live: its file is decoded after the call (§2e).
        decodeWanted = !discard && localMuxer != null
        // The muxer's own word (correction 3): FINALISED only when its stop (the trailer) returned and the read job had ended.
        val readEnded = audioPipeReadJob?.isCompleted != false
        finishState = when {
            localMuxer == null -> FinishState.UNKNOWN
            localMuxer.stopOk == true && readEnded -> FinishState.FINALISED
            else -> FinishState.UNFINALISED
        }
        CaptureEvidence.tell(appContext, listOfNotNull(localStreamEnd?.line())) // #278 (G12-A1), next line: the local path has no recorder to ask.
        appContext?.let { ctx -> CallEndLog.record(ctx, SafeLine.of(CallLines.ENG_ROUTE_LOCAL_SCRCPY, capturePathArg())) }
        runCatching { outputPfd?.close() }
        runCatching { takeJournal()?.close() } // unused by this path: the app's journal copy is closed with the output
        return finishRelease(discard)
    }

    @Volatile private var released = false

    private fun finishRelease(discard: Boolean): Boolean {
        // The recorder's session is stopped (or never was ours): it no longer belongs to this process.
        releaseSession()
        when {
            // #403: the stuck-mic heal or the orphan check stopped this session and marked its file for the rescue, which publishes
            // it. Publishing it here too would copy and delete the file under the rescue; discarding it would lose the call.
            stagingFile?.let(StagingNote::isRescueOwned) == true -> leaveStagingToRescue()
            discard -> discardStaging()
            else -> finalizeStagingIfNeeded()
        }
        return true
    }

    /** The staged file is the rescue's now: forget it here without touching the file or its note (#403). */
    private fun leaveStagingToRescue() {
        val temp = stagingFile ?: return
        AppLogger.i(TAG, "The staged capture was stopped and marked for the rescue; the rescue publishes it, not this release")
        stagingFile = null
        pendingFolderUri = null
        pendingFileName = null
        pendingMimeType = null
        if (isWaitingOutput) isWaitingOutput = false
        LiveStagingFiles.release(temp)
        rescueHasFile = true
        // The mark proves the hand-over began, not that the rescue was queued (the process can die between the two): queue it here too.
        // The worker also runs from the boot-time scan, which finds a marked staging file whatever scheduled it.
        appContext?.let { ctx ->
            CutOffRescueWorker.schedule(ctx)
            CallEndLog.record(ctx, SafeLine.of(CallLines.ENG_RESCUE_QUEUED_AT_RELEASE))
        }
    }

    /**
     * Review C2: before this call's recording starts, settle a session the recorder is still running for a
     * CallVault process that is gone. Its start used to be ignored ("already recording") while this side
     * reported success, and the call went into the earlier call's file (N4). An orphan whose call is over is
     * stopped (and rescued under its own name) and this start goes ahead; one that may be this live call's
     * own recording (Q25) is kept and nothing new starts; a recorder still busy is a failed start, said so.
     */
    private fun admitStart(context: Context, startPath: StartPath): Boolean {
        val startWord: Arg = CallWords.word(startPath.word)
        val t0 = android.os.SystemClock.elapsedRealtime()
        var outcome = OrphanRecorderSession.resolve(context, startPath.settleTrigger, exclude = stagingFile)
        var verdict = startVerdict(outcome, startPath.settleTrigger)
        if (verdict == OrphanSessionPolicy.StartVerdict.WAIT_FOR_OWNER) {
            // C1: the app call this phone call interrupted is being stopped on another thread. The phone call must
            // not be lost to that: wait (bounded) for the stop, then decide again.
            val freed = DaemonSessionOwnership.awaitOthersReleased(this, OWNER_RELEASE_WAIT_MS)
            CallEndLog.record(
                context,
                SafeLine.of(CallLines.ENG_START_WAITED, startWord, Arg.ms(android.os.SystemClock.elapsedRealtime() - t0), Arg.flag(freed)),
            )
            outcome = OrphanRecorderSession.resolve(context, startPath.settleTriggerAfterWaiting, exclude = stagingFile)
            verdict = startVerdict(outcome, startPath.settleTriggerAfterWaiting).takeUnless { it == OrphanSessionPolicy.StartVerdict.WAIT_FOR_OWNER }
                ?: OrphanSessionPolicy.StartVerdict.FAIL_BUSY
        }
        val tookMs = android.os.SystemClock.elapsedRealtime() - t0
        if (outcome.action != OrphanSessionPolicy.Action.NONE) {
            CallEndLog.record(context, SafeLine.of(CallLines.ENG_START_SESSION_CHECK, startWord, Arg.code(outcome.action), Arg.code(verdict), Arg.ms(tookMs)))
        }
        when (verdict) {
            OrphanSessionPolicy.StartVerdict.START -> return false
            OrphanSessionPolicy.StartVerdict.KEEP_OWN -> {
                // Item 6: the busy session is this engine's own capture for this very call (an app-call mix start that
                // did not confirm, and did not confirm it stopped either). It is the call's recording: kept, never an error.
                CallEndLog.record(context, SafeLine.of(CallLines.ENG_START_KEEP_OWN, startWord))
                return true
            }
            OrphanSessionPolicy.StartVerdict.FAIL_BUSY, OrphanSessionPolicy.StartVerdict.WAIT_FOR_OWNER -> {
                val why = "The recorder is still recording another session (action=${outcome.action}, " +
                    "still recording=${outcome.stillRecording ?: "?"}); it would ignore this call's start"
                CallEndLog.record(context, SafeLine.of(CallLines.ENG_START_BUSY, startWord, Arg.code(outcome.action)))
                throw PipelineInitializationException(
                    noticeRes = R.string.recording_error_start_failed,
                    technicalLogMessage = why,
                )
            }
            OrphanSessionPolicy.StartVerdict.ADOPT -> {
                CallEndLog.record(context, SafeLine.of(CallLines.ENG_START_ADOPT, startWord))
                throw OrphanSessionKeptException("Recorder already recording a live call for a killed CallVault process; not starting a second recording")
            }
            OrphanSessionPolicy.StartVerdict.WATCH_HAS_IT -> throw WatchSessionOwnsCallException.logged(context, startPath.word) // design 2026-12-10 §5.4
        }
    }

    private fun startVerdict(outcome: OrphanRecorderSession.Outcome, trigger: SettleTrigger) = OrphanSessionPolicy.forStart(outcome.action, outcome.stillRecording,
        ownedBySelf = DaemonSessionOwnership.isOwnedBy(this), otherOwnerReleasing = DaemonSessionOwnership.othersAllReleasing(this), trigger = trigger)

    /** Claims the recorder's session for this engine and records which staged file it writes, across a kill (C2). */
    private fun claimSession(context: Context) {
        DaemonSessionOwnership.claim(this)
        OrphanRecorderSession.noteSessionStarted(context, stagingFile)
    }

    /** Gives the claim back; [ended] when the recorder's session is known to be over. */
    private fun releaseSession(ended: Boolean = true) {
        val wasOwned = DaemonSessionOwnership.isOwnedBy(this)
        // The session record first, then the claim: a check that sees the claim gone must find no stale record to adopt.
        if (wasOwned && ended) appContext?.let { OrphanRecorderSession.noteSessionEnded(it, stagingFile) }
        DaemonSessionOwnership.release(this)
    }

    /**
     * Item 8: this engine is being dropped by its owner without a normal [release] (a start that threw something
     * unexpected). Its claim must not outlive it, or every later orphan check reads the recorder as ours.
     */
    fun abandonClaim() {
        if (!DaemonSessionOwnership.isOwnedBy(this)) return
        AppLogger.w(TAG, "Engine dropped without a release; giving its recorder claim back")
        releaseSession(ended = false)
    }

    /**
     * A discard whose stop was not confirmed: the capture may still be writing. Nothing is closed or
     * published, and the engine is not marked released, so the call-end release asks the recorder
     * to stop again and finalises the whole call into one file.
     */
    private fun keepForCallEnd(): Boolean {
        released = false
        AppLogger.w(TAG, "Capture did not confirm it stopped; leaving it in place for the call-end release")
        return false
    }

    /** Deletes the staged capture without publishing it. Nothing ever reaches the user's folder. */
    private fun discardStaging() {
        val temp = stagingFile ?: return
        stagingFile = null
        pendingFolderUri = null
        pendingFileName = null
        pendingMimeType = null
        if (isWaitingOutput) {
            isWaitingOutput = false
            LiveStagingFiles.release(temp)
        }
        val bytes = temp.length()
        runCatching { StagingNote.fileFor(temp).delete() }
        val deleted = runCatching { temp.delete() }.getOrDefault(false)
        AppLogger.i(TAG, "Discarded the staged capture ($bytes bytes, deleted=$deleted); nothing published")
    }

    /**
     * When the recording was staged to an internal temp file (the SAF provider refused `"rw"`), copy the
     * now-finalised container into the SAF destination write-only, then delete the temp. No-op on the
     * normal direct-to-SAF path. MUST run only AFTER [outputPfd] is closed (so the container is complete).
     *
     * On copy failure the temp is intentionally KEPT (so nothing is lost) and the SAF file is left empty
     * — the caller's existing 0-byte handling then reports an honest failure instead of cataloguing junk.
     */
    private fun finalizeStagingIfNeeded() {
        val temp = stagingFile ?: return
        stagingFile = null
        val ctx = appContext
        val folder = pendingFolderUri
        val name = pendingFileName
        val mime = pendingMimeType
        pendingFolderUri = null
        pendingFileName = null
        pendingMimeType = null

        if (isWaitingOutput) {
            // The folder was not usable at the start (review N5): keep it under its name, to be saved later.
            isWaitingOutput = false
            if (ctx == null || name == null || mime == null) {
                AppLogger.e(TAG, "Cannot keep the waiting recording (details missing); it stays at ${temp.path}")
                return
            }
            val bytes = temp.length()
            if (WaitingRecordings.end(ctx, temp, name, mime, kind = WaitingRecordings.Kind.PHONE_CALL)) {
                waitingRecording = temp
                lastCapturedByteCount = bytes
            } else {
                waitingEmpty = true
            }
            return
        }
        if (ctx == null || folder == null || name == null || mime == null) {
            AppLogger.e(TAG, "Cannot publish staged recording (destination details missing); temp left at ${temp.path}")
            return
        }
        if (!temp.exists() || temp.length() == 0L) {
            // Nothing is created in the user's folder in this case, which is the point: a capture that
            // produced no audio leaves no misleading file behind.
            AppLogger.w(TAG, "Staged recording is empty — publishing nothing (capture never produced audio)")
            runCatching { temp.delete() }
            capturedNothing = true
            return
        }

        val bytes = temp.length()
        // The stop path: the register and the resume token are written non-durably (G16 N8); the call end never adopts.
        val tokenToNote = com.baba.callvault.system.storage.SafPublish.noteCallbacks(temp, durable = false)
        val published = SafHelper.publishStagedRecording(
            ctx, folder, name, mime, temp, com.baba.callvault.system.storage.StagingRegister.Caller.CALL, durable = false, onCreated = tokenToNote, onRenamed = tokenToNote,
        )
        if (published != null) {
            currentRecordingUri = published
            // Trust this measured count downstream — the destination (e.g. Google Drive) may report
            // length 0 right after the write, which would trip the empty-recording guard.
            lastCapturedByteCount = bytes
            AppLogger.i(TAG, "Published recording → $published ($bytes bytes)")
            runCatching { temp.delete() }
        } else {
            // Kept, not deleted: an unpublished recording on internal storage can still be recovered,
            // and a deleted one cannot.
            AppLogger.e(TAG, "Failed to publish staged recording into $folder; keeping temp at ${temp.path}")
            // The folder was lost during the call (review 2026-11-20): move it into waiting storage, to be saved into
            // whichever folder is usable later, instead of the rescue retrying the lost folder for ever. If the move
            // fails it stays in staging, as before.
            WaitingRecordings.adopt(ctx, temp, name, mime, kind = WaitingRecordings.Kind.PHONE_CALL, finished = false, durable = false)?.let { adopted ->
                waitingRecording = adopted
                lastCapturedByteCount = bytes
            }
        }
    }

    /**
     * Trigger the normal [release] flow, then followed by an attempt to delete the incomplete recording file if it was created
     * during the pipeline initialization.
     */
    fun cancel(context: Context) {
        release()
        try {
            // Usually there is nothing here: the destination is not created until a recording has been
            // made, so a failed start leaves the user's folder untouched. Kept for the case where
            // release() managed to publish before the cancel arrived.
            currentRecordingUri?.let { uri ->
                DocumentFile.fromSingleUri(context, uri)?.delete()
            }
            currentRecordingUri = null
            AppLogger.d(TAG, "Cleaned up after start failure")
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed to cleanup after start failure", e)
        }
    }
}

/**
 * Custom exception to carry a user-friendly message for UI display
 * and a technical log message for debugging when the pipeline initialization fails.
 */
open class PipelineInitializationException(
    /** The notice text the user sees: a string resource, never an exception message (W3-G12 §4.1); 0 for none. */
    @param:androidx.annotation.StringRes val noticeRes: Int,
    technicalLogMessage: String,
    cause: Throwable? = null
) : Exception(technicalLogMessage, cause)

/**
 * The recorder is already recording this call for a CallVault process the phone killed mid-call (quirk Q25),
 * so no second recording is started and nothing failed: that session is the call's recording, and it is
 * stopped and rescued under its own name when the call ends (review C2). The caller shows no error.
 */
open class OrphanSessionKeptException(technicalLogMessage: String) :
    PipelineInitializationException(noticeRes = 0, technicalLogMessage = technicalLogMessage)

