/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.system.diagnostics.CallWords
import com.baba.callvault.system.storage.LiveStagingFiles
import com.baba.callvault.system.storage.OrphanStop
import com.baba.callvault.system.storage.StagingNote
import com.baba.callvault.system.storage.WaitingRecordings
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.LogTemplate
import java.io.File

/**
 * After the stuck-microphone heal stopped the app's own handoff session because nobody owned it, the session's file has to
 * go somewhere: the engine's release, which normally publishes it, never runs for that session. The file is the STOPPED
 * SESSION'S OWN (kept with its id by the handoff receiver); the orphan session record is never read or cleared here, since it
 * may name another session. A noted file is marked as saved in full (it ran past its call's end, so the rescue matches it with
 * [com.baba.callvault.system.storage.CutOffRescuePolicy.matchCompleteCall], never as a cut-off) and queued for the instant
 * rescue. One in waiting storage is finished there. One without a readable note is left alone and logged. Nothing is deleted.
 */
object OwnCaptureHandOver {
    enum class Result { CATALOGUED_DIRECT, SAVED_IN_FULL, STOPPED_NOT_FULL, NO_FILE, MARK_FAILED, WAITING_KEPT }

    /** How long a late encoder is waited for before the file is handed over regardless. Like the engine's late finish. */
    const val ENCODER_WAIT_MS = 60_000L

    /** What the hand-over needs from the phone; a fake in tests. Nothing here reads or clears the orphan session record. */
    interface Env {
        fun callLoggedAfter(sinceMillis: Long): Boolean?
        fun callEndedAt(): Long?
        fun now(): Long
        fun scheduleRescueNow(file: File)
        fun scheduleRescue()
        /** The file is in waiting storage: finish it there. */
        fun finishWaiting(file: File, name: String, mimeType: String): Boolean
        /**
         * The session wrote straight into the user's folder (no staging file): add that file to the library at once (#403).
         * False when the library write failed; the folder scan then finds the file later, nothing is deleted either way.
         */
        fun catalogueDirect(output: DirectOutput): Boolean = false
        /** The text form: only for an Env that has not taken [recordLine] (a test fake); the phone side (MicOpAutoHeal) overrides [recordLine] instead. */
        fun record(line: String) {}

        /**
         * The typed form (BabApps #484, R1): what the hand-over writes. It renders into [record] unless the Env takes the typed
         * line directly, as the phone side does (R3B); a fake in a test still reads the same text.
         */
        fun recordLine(line: SafeLine) = record(line.render())
    }

    /** The session's own file in the user's folder, when it had no staging file (the receiver's [com.baba.callvault.services.recording.handoff.HandoffReceiver.DirectOutput]). */
    typealias DirectOutput = com.baba.callvault.services.recording.handoff.HandoffReceiver.DirectOutput

    fun handOver(env: Env, file: File?, lateEncoder: Thread?, waitMs: Long = ENCODER_WAIT_MS, direct: DirectOutput? = null): Result {
        if (file == null) {
            if (direct == null) {
                env.recordLine(SafeLine.of(CallLines.OWN_NO_FILE))
                return Result.NO_FILE
            }
            // The file is in the user's folder already; the encoder ends it (bounded as below), then it is catalogued.
            if (lateEncoder != null && lateEncoder.isAlive) {
                runCatching { lateEncoder.join(waitMs) }
                if (lateEncoder.isAlive) env.recordLine(SafeLine.of(CallLines.OWN_ENCODER_STILL_WRITING, Arg.recording(direct.displayName), Arg.seconds(waitMs / 1000)))
            }
            val ok = runCatching { env.catalogueDirect(direct) }.getOrDefault(false)
            env.recordLine(SafeLine.of(CallLines.OWN_DIRECT_CATALOGUED, Arg.recording(direct.displayName), Arg.flag(ok)))
            return Result.CATALOGUED_DIRECT
        }
        val name = Arg.recording(file.name)
        // The encoder still writes the file: it is registered as live (the rescue leaves it alone) until the encoder ends, for
        // at most the bound, as the engine's late finish does. After the bound it is released anyway: pinned live forever it
        // would never be rescued.
        if (lateEncoder != null && lateEncoder.isAlive) {
            LiveStagingFiles.register(file)
            try {
                runCatching { lateEncoder.join(waitMs) }
                if (lateEncoder.isAlive) {
                    env.recordLine(SafeLine.of(CallLines.OWN_ENCODER_STILL_WRITING, name, Arg.seconds(waitMs / 1000)))
                }
            } finally {
                LiveStagingFiles.release(file)
            }
        }
        val note = StagingNote.fileFor(file).takeIf { it.exists() }?.let { runCatching { StagingNote.decode(it.readText()) }.getOrNull() }
        if (note == null) {
            env.recordLine(SafeLine.of(CallLines.OWN_NO_NOTE, name))
            return Result.MARK_FAILED
        }
        if (WaitingRecordings.isWaitingRecording(file)) {
            if (file.length() <= 0L) {
                env.recordLine(SafeLine.of(CallLines.OWN_WAITING_EMPTY, name))
                return Result.MARK_FAILED
            }
            val kept = env.finishWaiting(file, note.fileName, note.mimeType)
            env.recordLine(SafeLine.of(CallLines.OWN_WAITING_FINISHED, name, Arg.flag(kept)))
            return Result.WAITING_KEPT
        }
        // Saved in full unless the same guards as the orphan settle say it may span two calls: a later call in the call log, or an
        // unreadable log. A handoff session is always a phone call (an app call takes another path).
        var callEnded = true
        var why: LogTemplate? = null
        val other = env.callLoggedAfter(note.startedAtMillis + OrphanSessionPolicy.SAME_CALL_LOG_SLACK_MS)
        if (other != false) {
            callEnded = false
            why = if (other == true) CallLines.OWN_WHY_LATER_CALL else CallLines.OWN_WHY_LOG_UNREAD
        }
        val ranOn = OrphanSessionPolicy.ranOnSeconds(env.now(), env.callEndedAt(), note.startedAtMillis) ?: 0
        val marked = StagingNote.markOrphanStop(file, if (callEnded) OrphanStop.CALL_ENDED else OrphanStop.STOPPED, ranOn, appCall = false, durable = false)
        if (!marked) {
            env.recordLine(SafeLine.of(CallLines.OWN_MARK_FAILED, name))
            return Result.MARK_FAILED
        }
        env.scheduleRescueNow(file)
        env.scheduleRescue()
        env.recordLine(
            if (callEnded) SafeLine.of(CallLines.OWN_HANDED_FULL, Arg.seconds(ranOn.toLong()))
            else SafeLine.of(CallLines.OWN_HANDED_NOT_FULL, CallWords.word(why ?: CallLines.OWN_WHY_LOG_UNREAD)),
        )
        return if (callEnded) Result.SAVED_IN_FULL else Result.STOPPED_NOT_FULL
    }
}
