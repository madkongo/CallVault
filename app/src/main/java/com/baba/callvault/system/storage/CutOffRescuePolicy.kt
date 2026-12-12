/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.health.CallLogEntry
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RescueLines

/** What to do with one staged recording a finished call did not publish. */
enum class RescueDecision {
    /** A call is up or the file changed recently: it may still be being written. Look again later. */
    WAIT,

    /** Publish it under the name its note gives. */
    SAVE_NAMED,

    /**
     * A non-empty staged file with NO note beside it: we cannot tell a genuine cut-off from a
     * normally-finished call whose temp was merely orphaned. Left in place — never published, never
     * reported. See [decide].
     */
    LEAVE_UNATTRIBUTED,

    /** Zero bytes: there is no audio to save, only a file to remove. */
    DISCARD_EMPTY,
}

/**
 * The rules for saving a recording cut off by CallVault being killed (backlog #4, a tester 2026-09-28).
 *
 * Three promises: a recording still being made is never touched; nothing holding audio is ever deleted;
 * and a call is only reported "cut off" when we can actually attribute the file to an interrupted
 * recording — i.e. it has a [StagingNote]. A staged temp with no note is UNCLASSIFIABLE: it is equally a
 * cut-off from an old build OR a normally-published call whose temp lingered. The first release guessed
 * "cut off" for these and cried wolf on a pre-2.4.4 leftover (OP12, 2026-09-29, `recovered_20260928_…`),
 * so a no-note file is now left alone. The cost is that a genuine cut-off from before notes existed is
 * not auto-recovered; that is far better than a false "a call was cut off" on a call that recorded fine.
 */
object CutOffRescuePolicy {
    /**
     * How long a staged file must have been untouched before it counts as abandoned. A live recording is
     * written every few hundred milliseconds, so 90 s of silence cannot be one that is still running.
     */
    const val QUIET_MS = 90_000L

    /** A file that has waited with a call up for this long, continuously, is a stuck state, not a long call. */
    const val BUSY_BACKOFF_AFTER_MS = 60 * 60_000L

    /** The ordinary request's delay once backed off (battery); a call end returns it to normal. */
    const val BUSY_BACKOFF_DELAY_MS = 30 * 60_000L

    /** Whether the continuous "call up" wait that began at [busySince] (0 = not waiting) has lasted into back-off. */
    fun shouldBackOff(busySince: Long, now: Long): Boolean = busySince > 0L && now - busySince >= BUSY_BACKOFF_AFTER_MS

    /** How many 15 s re-checks a marked file gets before the ordinary quiet-wait request takes over. */
    const val CONFIRMED_MAX_RECHECKS = 8

    /** What a marked file that still waits does next: look again soon, or hand over to the ordinary quiet-wait request. */
    fun handOverToQuietWait(attempt: Int): Boolean = attempt + 1 >= CONFIRMED_MAX_RECHECKS

    /** The quiet a file the recorder confirmed stopped must still show: more than twice the recorder's 6 s stop wait. */
    const val CONFIRMED_QUIET_MS = 15_000L

    /**
     * @param ownedByLiveRecording a recording in this process still owns the file ([LiveStagingFiles]): a paused
     *   recording is quiet for as long as the pause lasts, and a LINE call shows no call mode (review C12).
     * @param confirmedStopped the recorder was asked to stop this very file and confirmed it no longer records
     *   ([com.baba.callvault.services.recording.OrphanRecorderSession]). The 90 s quiet wait,
     *   which only exists to guess that, does not apply; the short [CONFIRMED_QUIET_MS] does. A live recording here wins.
     */
    fun decide(
        hasNote: Boolean,
        sizeBytes: Long,
        ageMs: Long,
        callActive: Boolean,
        ownedByLiveRecording: Boolean = false,
        confirmedStopped: Boolean = false,
    ): RescueDecision = when {
        ownedByLiveRecording -> RescueDecision.WAIT
        // A call that is up holds even a stopped file back: publishing would start Whisper and the Drive copy under it.
        callActive -> RescueDecision.WAIT
        !confirmedStopped && ageMs < QUIET_MS -> RescueDecision.WAIT
        // The recorder answers "not recording" before the muxer's trailer is written (stopRecording returns after
        // its 6 s wait even if teardown still runs). A short quiet guard keeps a truncated copy from being published.
        confirmedStopped && ageMs < CONFIRMED_QUIET_MS -> RescueDecision.WAIT
        // A note is what proves this file is an interrupted recording (the publish path deletes the temp
        // on success, so a note-bearing temp that survived is genuinely a cut-off). Empty-vs-note order:
        // an empty note-bearing temp still holds no audio, so cleaning it is right.
        hasNote && sizeBytes < NO_AUDIO_BELOW_BYTES -> RescueDecision.DISCARD_EMPTY
        hasNote -> RescueDecision.SAVE_NAMED
        // No note: unclassifiable. Leave it — do not publish, do not notify, do not delete (it may hold
        // audio from an old-build cut-off the user could still want).
        else -> RescueDecision.LEAVE_UNATTRIBUTED
    }

    /**
     * Below this a staged file holds only container headers, no audio (review N1: a call that never connected left a
     * 191-byte, 0.04 s Ogg). Opus at the app's rates is several KB per second, so nothing with real audio is this small.
     */
    const val NO_AUDIO_BELOW_BYTES = 256L

    /** Why the process ended, as far as the system's exit record says. */
    enum class CutOffCause {
        /** CallVault itself crashed (Java or native): the notice must not blame the phone. */
        CRASH,

        /** Anything else, including no matching record: the long-standing "the phone closed CallVault" wording. */
        PHONE_CLOSED,
    }

    /** One entry of Android's process-exit history, reduced to what [causeFor] needs. */
    data class ExitRecord(val timestampMillis: Long, val crashed: Boolean)

    /** An exit counts for a cut-off file when it falls this far before or after the file's last write. */
    private const val EXIT_BEFORE_SLACK_MS = 10_000L
    private const val EXIT_AFTER_SLACK_MS = 120_000L

    /**
     * CRASH when a crash exit sits at the moment the file stopped growing ([cutAt]): both field cases
     * had the exit within the same second as the last write. Any other exit, or none, is PHONE_CLOSED
     * so the wording only changes on evidence.
     */
    fun causeFor(exits: List<ExitRecord>, cutAt: Long): CutOffCause =
        if (exits.any { it.crashed && it.timestampMillis in (cutAt - EXIT_BEFORE_SLACK_MS)..(cutAt + EXIT_AFTER_SLACK_MS) }) {
            CutOffCause.CRASH
        } else {
            CutOffCause.PHONE_CLOSED
        }

    /**
     * What one staged recording holds, for the always-on log (BabApps item 104: ten rec_stage_* files sat unexplained for
     * days, so each sweep now says what each holds: size, age and whether a recovery note sits beside it).
     */
    fun stagedFileLine(name: String, bytes: Long, ageMs: Long, hasNote: Boolean): SafeLine =
        SafeLine.of(RescueLines.CUTOFF_STAGED_FILE, Arg.recording(name), Arg.bytes(bytes), Arg.seconds(ageMs.coerceAtLeast(0L) / 1000), Arg.flag(hasNote))

    /**
     * Lets that line through once per file and size: a sweep repeats every couple of minutes while a file waits, and
     * repeating it would push a live call's lines out of the bounded log. A file that grew or shrank is said again.
     */
    class StagedLineGate {
        private val lastSize = java.util.concurrent.ConcurrentHashMap<String, Long>()
        fun shouldLog(name: String, bytes: Long): Boolean = lastSize.put(name, bytes) != bytes

        /** Forgets files that are no longer staged, so the gate stays as small as the staging folder. */
        fun retain(present: Set<String>) { lastSize.keys.retainAll(present) }
    }

    /** "0:03", "12:07", "1:02:09": the length of the saved part, in digits so it needs no translation. */
    fun savedLengthLabel(millis: Long): String {
        val total = (millis.coerceAtLeast(0L) + 500L) / 1000L
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(java.util.Locale.ROOT, h, m, s)
        else "%d:%02d".format(java.util.Locale.ROOT, m, s)
    }

    /** Slack around a call's logged start/end: the log's clock, ringing and hang-up are all a little off. */
    private const val CALL_MATCH_SLACK_MS = 60_000L

    /** How long before the recording started its call may have started: ringing plus answering. */
    private const val MAX_RING_BEFORE_RECORDING_MS = 5 * 60_000L

    /**
     * The call-log entry a cut-off recording belongs to: the call that was up at [cutAt] (the file's last
     * write) and, when the note says when the recording started, one that began shortly before that. The
     * newest wins. Null when no call fits — then nothing about any call is claimed.
     */
    fun matchCall(entries: List<CallLogEntry>, recordingStartedAt: Long?, cutAt: Long): CallLogEntry? =
        entries.filter { call ->
            val end = call.startedAt + call.durationSeconds * 1_000L
            val upAtCut = call.startedAt - CALL_MATCH_SLACK_MS <= cutAt && cutAt <= end + CALL_MATCH_SLACK_MS
            val startsWithRecording = recordingStartedAt == null ||
                call.startedAt in (recordingStartedAt - MAX_RING_BEFORE_RECORDING_MS)..(recordingStartedAt + CALL_MATCH_SLACK_MS)
            upAtCut && startsWithRecording
        }.maxByOrNull { it.startedAt }

    /**
     * The call a SAVED-IN-FULL file belongs to: it started with the recording and ended before the cut (a recording that
     * ran on past its call's end has its last write long after the call, so "up at the cut" would miss it). The newest wins.
     * Null without a recording start time: nothing would tie a call to the file.
     */
    fun matchCompleteCall(entries: List<CallLogEntry>, recordingStartedAt: Long?, cutAt: Long): CallLogEntry? =
        entries.filter { call ->
            val end = call.startedAt + call.durationSeconds * 1_000L
            // Without a start time nothing ties a call to this file: claim none rather than an unrelated earlier call.
            val startsWithRecording = recordingStartedAt != null &&
                call.startedAt in (recordingStartedAt - MAX_RING_BEFORE_RECORDING_MS)..(recordingStartedAt + CALL_MATCH_SLACK_MS)
            startsWithRecording && end <= cutAt + CALL_MATCH_SLACK_MS
        }.maxByOrNull { it.startedAt }
}
