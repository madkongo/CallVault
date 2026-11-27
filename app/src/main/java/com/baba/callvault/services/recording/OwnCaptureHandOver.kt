/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.LiveStagingFiles
import com.baba.callvault.system.storage.OrphanStop
import com.baba.callvault.system.storage.StagingNote
import com.baba.callvault.system.storage.WaitingRecordings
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
    enum class Result { SAVED_IN_FULL, STOPPED_NOT_FULL, NO_FILE, MARK_FAILED, WAITING_KEPT }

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
        fun record(line: String)
    }

    fun handOver(env: Env, file: File?, lateEncoder: Thread?, waitMs: Long = ENCODER_WAIT_MS): Result {
        if (file == null) {
            env.record("mic heal: own capture stopped; no session file is known for it, so nothing was marked")
            return Result.NO_FILE
        }
        val name = CallEndLog.safeName(file.name)
        // The encoder still writes the file: it is registered as live (the rescue leaves it alone) until the encoder ends, for
        // at most the bound, as the engine's late finish does. After the bound it is released anyway: pinned live forever it
        // would never be rescued.
        if (lateEncoder != null && lateEncoder.isAlive) {
            LiveStagingFiles.register(file)
            try {
                runCatching { lateEncoder.join(waitMs) }
                if (lateEncoder.isAlive) {
                    env.record("mic heal: own capture stopped; its encoder is still writing $name after ${waitMs / 1000} s; handed over regardless, the rescue waits until the file is quiet")
                }
            } finally {
                LiveStagingFiles.release(file)
            }
        }
        val note = StagingNote.fileFor(file).takeIf { it.exists() }?.let { runCatching { StagingNote.decode(it.readText()) }.getOrNull() }
        if (note == null) {
            env.record("mic heal: own capture stopped; $name has no readable note, so it was left alone (it is not marked, and no rescue is queued for it)")
            return Result.MARK_FAILED
        }
        if (WaitingRecordings.isWaitingRecording(file)) {
            if (file.length() <= 0L) {
                env.record("mic heal: own capture stopped; the waiting recording $name holds no audio; left alone")
                return Result.MARK_FAILED
            }
            val kept = env.finishWaiting(file, note.fileName, note.mimeType)
            env.record("mic heal: own capture stopped; its file $name is in waiting storage and was finished there (kept=$kept); it is saved when a folder is usable")
            return Result.WAITING_KEPT
        }
        // Saved in full unless the same guards as the orphan settle say it may span two calls: a later call in the call log, or an
        // unreadable log. A handoff session is always a phone call (an app call takes another path).
        var callEnded = true
        var why = ""
        val other = env.callLoggedAfter(note.startedAtMillis + OrphanSessionPolicy.SAME_CALL_LOG_SLACK_MS)
        if (other != false) {
            callEnded = false
            why = if (other == true) "a later call is in the call log (the file may span two calls)" else "the call log could not be read"
        }
        val ranOn = OrphanSessionPolicy.ranOnSeconds(env.now(), env.callEndedAt(), note.startedAtMillis) ?: 0
        val marked = StagingNote.markOrphanStop(file, if (callEnded) OrphanStop.CALL_ENDED else OrphanStop.STOPPED, ranOn, appCall = false, durable = false)
        if (!marked) {
            env.record("mic heal: own capture stopped; could not mark $name as stopped; it was left alone")
            return Result.MARK_FAILED
        }
        env.scheduleRescueNow(file)
        env.scheduleRescue()
        env.record(
            if (callEnded) "mic heal: own capture stopped; its file was handed to the rescue as saved in full (ran on $ranOn s after its call)"
            else "mic heal: own capture stopped; its file was handed to the rescue as stopped, not saved in full: $why",
        )
        return if (callEnded) Result.SAVED_IN_FULL else Result.STOPPED_NOT_FULL
    }
}
