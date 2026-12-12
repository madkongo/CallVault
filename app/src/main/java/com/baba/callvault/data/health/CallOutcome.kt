/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

/**
 * What a finished call proved. Only [com.baba.callvault.services.recording.verdict.CallVerdict.judge] makes one: nothing on
 * any capture path writes an outcome by hand (BabApps #432).
 */
sealed interface CallOutcome {
    /** The file was finished cleanly, its levels were measured, and the call is known to have connected (or sound was heard). */
    data object Verified : CallOutcome

    data class Failed(val reason: FailureReason, val detail: String? = null) : CallOutcome

    /**
     * The call never connected (rang out, was rejected, a stub). Not a failure of the recorder and not a verification:
     * no notice, and the health card changes only by having seen the call.
     */
    data object NotConnected : CallOutcome

    /**
     * Nothing proves the call recorded well and nothing proves it did not (the file was not known to be finished, the levels
     * were not measured, or the connection could not be read). Never Verified, never an alarm: the card keeps its last
     * "verified" date, and the reason goes to the always-on log.
     */
    data class Unverified(val reason: UnverifiedReason) : CallOutcome
}

/** Why a call is [CallOutcome.Unverified]. */
enum class UnverifiedReason {
    /** The recorder did not say the container was finished (an older recorder, or an unknown path). */
    FINISH_UNKNOWN,

    /** The container was still being written when the call ended. */
    FINISH_UNFINALISED,

    /** The capture measured no levels (scrcpy path, an older recorder, or a cut-off levels line). */
    NOT_MEASURED,

    /** Whether the call connected could not be read, and nothing was heard to show it did. */
    CONNECTION_UNKNOWN,

    /** The call ended in a long stretch of exact zeros and whether it was on hold could not be read. */
    HOLD_UNKNOWN,

    /** A takeover resumed the recording after a gap: part of the call is not in the file (G02-D2, #400, r2 H3). Recorded, never verified, never an alarm. */
    GAP_RESUMED,

    /** The level record was cut at its size cap, so the cut part was not measured (never read as silence or as sound). */
    TRUNCATED,

    /** The capture's read or encode thread died with an exception (BabApps #185, C38): the file holds only what came before, so it is never verified. */
    CAPTURE_FAULT,
}

/**
 * Persists [outcome] and remembers that this call was observed at all. Only a verified call or a failure changes the health
 * card: [CallOutcome.NotConnected] and [CallOutcome.Unverified] leave it as it was, so an unknown call neither confirms the
 * set-up nor raises an alarm.
 */
fun SetupHealthStore.record(outcome: CallOutcome, atMillis: Long, label: String?, fingerprint: String, callAt: Long? = null, gapSeconds: Int = 0, gapUnchecked: Boolean = false) {
    observeCall(atMillis)
    when (outcome) {
        is CallOutcome.Verified -> recordVerified(atMillis, fingerprint)
        is CallOutcome.Failed -> recordFailure(atMillis, outcome.reason, label, callAt)
        // Finished and of real size but not checked: recorded, not verified, and it clears no failure. Every other unknown leaves the card as it was.
        is CallOutcome.Unverified -> when (outcome.reason) {
            // A gap is stated in the app, on the card, whatever the notification did (r3 H3), whichever of these verdicts the gapped file got (r4).
            UnverifiedReason.NOT_MEASURED -> recordRecorded(atMillis, unmeasurable = true, gapSeconds = gapSeconds, gapUnchecked = gapUnchecked)
            UnverifiedReason.CONNECTION_UNKNOWN, UnverifiedReason.TRUNCATED, UnverifiedReason.GAP_RESUMED ->
                recordRecorded(atMillis, unmeasurable = false, gapSeconds = gapSeconds, gapUnchecked = gapUnchecked)
            else -> Unit
        }
        is CallOutcome.NotConnected -> Unit
    }
}
