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
import java.io.File

/**
 * After the stuck-microphone heal stopped the app's own handoff session because nobody owned it, the session's file has to
 * go somewhere: the engine's release, which normally publishes it, never runs for that session. This hands the file to the
 * cut-off rescue the way [OrphanRecorderSession] does for an orphaned daemon recording, as saved in full: it ran past its call's
 * end, and the rescue matches it to its call by [com.baba.callvault.system.storage.CutOffRescuePolicy.matchCompleteCall],
 * never as a cut-off. Nothing is deleted or altered beyond the note's stop marker.
 */
object OwnCaptureHandOver {
    enum class Result { SAVED_IN_FULL, STOPPED_NOT_FULL, NO_FILE, MARK_FAILED }

    /** How long a late encoder is waited for before the file is handed over regardless. Like the engine's late finish. */
    const val ENCODER_WAIT_MS = 60_000L

    fun handOver(env: OrphanRecorderSession.Environment, lateEncoder: Thread?, waitMs: Long = ENCODER_WAIT_MS): Result {
        val file = env.orphanStagingFile(null)
        if (file == null) {
            env.record("mic heal: own capture stopped; no session file is recorded, so the quiet-wait rescue covers it")
            env.scheduleRescue()
            return Result.NO_FILE
        }
        // The encoder still writes the file: it is registered as live (the rescue leaves it alone) until the encoder ends, for
        // at most the bound, as the engine's late finish does. After the bound it is released anyway: pinned live forever it
        // would never be rescued.
        if (lateEncoder != null && lateEncoder.isAlive) {
            LiveStagingFiles.register(file)
            try {
                runCatching { lateEncoder.join(waitMs) }
                if (lateEncoder.isAlive) {
                    env.record("mic heal: own capture stopped; its encoder is still writing ${CallEndLog.safeName(file.name)} after ${waitMs / 1000} s; handed over regardless, the rescue waits until the file is quiet")
                }
            } finally {
                LiveStagingFiles.release(file)
            }
        }
        val startedAt = env.orphanStartedAt(null)
        // Saved in full unless the same guards as the orphan settle say it may span two calls: a later call in the call log, or
        // an unreadable log for a phone call. An app call has no call-log row; the log cannot add a call to it.
        var callEnded = true
        var why = ""
        if (startedAt != null) {
            val other = env.callLoggedAfter(startedAt + OrphanSessionPolicy.SAME_CALL_LOG_SLACK_MS)
            if (other == true || (other == null && !env.orphanWasAppCall())) {
                callEnded = false
                why = if (other == true) "a later call is in the call log (the file may span two calls)" else "the call log could not be read"
            }
        }
        val ranOn = OrphanSessionPolicy.ranOnSeconds(env.now(), env.callEndedAt(), startedAt) ?: 0
        val marked = env.markOrphanStopped(file, callEnded, ranOn, env.orphanWasAppCall())
        val result: Result
        if (marked) {
            env.scheduleRescueNow(file)
            env.record(
                if (callEnded) "mic heal: own capture stopped; its file was handed to the rescue as saved in full (ran on $ranOn s after its call)"
                else "mic heal: own capture stopped; its file was handed to the rescue as stopped, not saved in full: $why",
            )
            result = if (callEnded) Result.SAVED_IN_FULL else Result.STOPPED_NOT_FULL
        } else {
            env.record("mic heal: own capture stopped; could not mark ${CallEndLog.safeName(file.name)} as stopped (no readable note); it waits for the quiet-wait rescue")
            result = Result.MARK_FAILED
        }
        env.clearSessionRecord(null)
        env.scheduleRescue()
        return result
    }
}
