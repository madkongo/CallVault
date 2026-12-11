/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * When the VoIP near side has read only zeros long enough to re-take the mic. Not thread-safe: one feeder owns it.
 *
 * Never while the capture is paused (review N20). A paused capture, including an app call held until it is answered,
 * encodes nothing, so a quiet mic costs nothing; re-taking it then only fights the calling app for the mic (37
 * re-takes in 25 s of a held WhatsApp call on the OP9). Chunks read while paused do not start a re-take; after the
 * resume the streak starts from zero, so a mic still dead after the answer is re-taken [limit] chunks later.
 *
 * Never once the call audio has ended or the capture is stopping or suspended ([onChunk]'s `blocked`).
 *
 * Never while the system mic is muted (the call app's mute button) unless Android calls the record silenced; see [onChunk].
 *
 * Never on a full run of zeros that Android says is not silenced (a pause in the call app's noise gate); see [onChunk].
 *
 * One exception, at the resume: when the pause ended on at least [limit] zero chunks in a row, the mic was already
 * silent for a full streak (the calling app likely took it during the hold), so the first quiet chunk after the
 * resume re-takes it at once instead of losing another [limit] chunks of the user's voice right after the answer.
 */
internal class QuietMicStreak(private val limit: Int, private val chunkMs: Long = 20L) {

    private var zeros = 0
    private var pausedZeros = 0
    private var mutedZeros = 0
    private var runCounted = false
    private var runChunks = 0
    private var longNoted = false
    private var longestRunChunks = 0
    private var longestRunChecks = 0
    private var runChecks = 0

    /** Unflagged runs that passed [LONG_RUN_MS]; each one is a possible dead mic that Android does not report. */
    @Volatile var longRuns = 0; private set

    /** Re-takes a mute spared: full streaks of zero chunks read while the mic was muted (for the always-on summary). */
    @Volatile var avoided = 0; private set

    /** Full quiet runs on an unmuted mic that Android said were not silenced: pauses, not re-taken (distinct runs). */
    @Volatile var quietRunsAvoided = 0; private set

    /** Full streaks inside those runs that were checked and answered "not silenced" (a long pause is checked again). */
    @Volatile var quietRunRechecks = 0; private set

    private fun endRun() { runCounted = false; runChunks = 0; runChecks = 0; longNoted = false }

    /** The always-on line for the avoided pauses; "" until one was. */
    fun diagnostics(): String =
        if (quietRunsAvoided == 0) ""
        else buildString {
            append("$QUIET_RUN_PREFIX: $quietRunsAvoided quiet runs ($quietRunRechecks checks), Android says not silenced: no re-take; ")
            append("longest ${longestRunChunks * chunkMs}ms ($longestRunChecks checks)")
            if (longRuns > 0) append("\n$QUIET_RUN_PREFIX: $longRuns runs over 10 s with Android saying not silenced and no re-take (a dead mic would look the same)")
        }

    companion object {
        private const val LONG_RUN_MS = 10_000L
        private const val QUIET_RUN_PREFIX = "VoIP near quiet runs"

        /** The quiet-run line inside the capture-health text, for the always-on log. */
        fun linesIn(health: String?): List<String> =
            health?.lineSequence()?.map { it.trim() }?.filter { it.startsWith(QUIET_RUN_PREFIX) }?.toList().orEmpty()
    }

    /**
     * True when the mic should be re-taken now; the streak then starts again. [silencedWhileMuted] is asked only when a
     * full streak completes while muted: a mute does not set Android's silenced flag, contention does.
     * [silencedOnRun] is asked when a full streak completes unmuted: false means a pause (no re-take, counted), true or
     * null (the platform will not say) re-takes.
     */
    fun onChunk(allZero: Boolean, paused: Boolean, muted: Boolean = false, blocked: Boolean = false, silencedWhileMuted: () -> Boolean = { false }, silencedOnRun: () -> Boolean? = { null }): Boolean {
        if (blocked) {
            // The call audio has ended, or the capture is stopping or suspended: a re-take cannot bring anything
            // back and only opens a microphone that then has to be closed again (review C120, GitHub #92).
            zeros = 0
            pausedZeros = 0
            mutedZeros = 0
            endRun()
            return false
        }
        if (muted) {
            // The call app's own mute zeroes the mic for as long as it lasts: nothing was silenced, and a re-take
            // would only churn our AudioRecord (OnePlus 9 Pro, WhatsApp mute: 29 and 22 re-takes in two mutes). The
            // streak is dropped, so the unmute starts from zero; a stale paused streak must not fire at the unmute.
            if (allZero) {
                mutedZeros++
                if (mutedZeros >= limit) {
                    mutedZeros = 0
                    // A mute does not set Android's "client silenced" flag, contention does: a full streak that Android
                    // calls silenced is a real silencing under a stale or coincident mute, so it is re-taken.
                    zeros = 0; pausedZeros = 0
                    if (silencedWhileMuted()) return true
                    avoided++
                }
            } else {
                mutedZeros = 0
            }
            zeros = 0
            pausedZeros = 0
            endRun()
            return false
        }
        mutedZeros = 0
        if (paused) {
            pausedZeros = if (allZero) pausedZeros + 1 else 0
            zeros = 0
            endRun()
            return false
        }
        if (pausedZeros >= limit) zeros = limit - 1
        pausedZeros = 0
        if (!allZero) {
            zeros = 0
            endRun()
            return false
        }
        zeros++
        runChunks++
        if (zeros < limit) return false
        zeros = 0
        // A real mic does not return exact zeros, but a call app's noise gate does in a pause (OnePlus 9 Pro, WhatsApp:
        // 33 re-takes in 40 s of ordinary speech pauses, each Android-says-not-silenced). Only a record Android calls
        // silenced, or one it will not answer for, is re-taken. A "no" is asked again after the next full streak, so a
        // silencing that begins inside a long pause is still caught within [limit] chunks.
        if (silencedOnRun() == false) {
            quietRunRechecks++
            if (!runCounted) { runCounted = true; quietRunsAvoided++ }
            runChecks++
            if (runChunks > longestRunChunks) { longestRunChunks = runChunks; longestRunChecks = runChecks }
            if (!longNoted && runChunks * chunkMs >= LONG_RUN_MS) { longNoted = true; longRuns++ }
            return false
        }
        endRun()
        return true
    }
}
