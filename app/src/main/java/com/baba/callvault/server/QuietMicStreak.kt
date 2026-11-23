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
 * One exception, at the resume: when the pause ended on at least [limit] zero chunks in a row, the mic was already
 * silent for a full streak (the calling app likely took it during the hold), so the first quiet chunk after the
 * resume re-takes it at once instead of losing another [limit] chunks of the user's voice right after the answer.
 */
internal class QuietMicStreak(private val limit: Int) {

    private var zeros = 0
    private var pausedZeros = 0
    private var mutedZeros = 0

    /** Re-takes a mute spared: full streaks of zero chunks read while the mic was muted (for the always-on summary). */
    @Volatile var avoided = 0; private set

    /**
     * True when the mic should be re-taken now; the streak then starts again. [silencedWhileMuted] is asked only when a
     * full streak completes while muted: a mute does not set Android's silenced flag, contention does.
     */
    fun onChunk(allZero: Boolean, paused: Boolean, muted: Boolean = false, blocked: Boolean = false, silencedWhileMuted: () -> Boolean = { false }): Boolean {
        if (blocked) {
            // The call audio has ended, or the capture is stopping or suspended: a re-take cannot bring anything
            // back and only opens a microphone that then has to be closed again (review C120, GitHub #92).
            zeros = 0
            pausedZeros = 0
            mutedZeros = 0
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
            return false
        }
        mutedZeros = 0
        if (paused) {
            pausedZeros = if (allZero) pausedZeros + 1 else 0
            zeros = 0
            return false
        }
        if (pausedZeros >= limit) zeros = limit - 1
        pausedZeros = 0
        if (!allZero) {
            zeros = 0
            return false
        }
        zeros++
        if (zeros < limit) return false
        zeros = 0
        return true
    }
}
