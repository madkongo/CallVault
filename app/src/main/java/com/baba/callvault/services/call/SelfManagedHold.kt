/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

/**
 * What the carrier capture should do for a self-managed app call (Meet and the like) while app-call recording is OFF (G03
 * design §5.4, N2-059). The phone-call recording starts at OFFHOOK for such a call because Android's phone-state broadcast fires
 * for it; our carrier capture then opens a second voice capture next to the call app's, which can silence the app's capture and
 * mute the user. The table below says when three POSITIVE signals agree that this is an app call and not a carrier call.
 *
 * SHIPS LOGGING-ONLY ([ENFORCED] is false): [action] always answers START_NOW, and the caller writes `self-managed call: would hold`
 * when [decide] says HOLD. The hold is switched on only if device run D7 shows our carrier capture silencing Meet's capture or the
 * far side not hearing the user; it is then re-reviewed against "nothing blocks the call path" (design L4), because it delays a
 * capture that, on three positive signals, is not a carrier call.
 */
object SelfManagedHold {

    /** False until D7 proves the hold is needed. Nothing may delay a carrier capture while it is false. */
    const val ENFORCED = false

    /** Telecom's `isInManagedCall`: a managed (carrier) call is one only a real carrier ConnectionService makes. */
    enum class Telecom { NO_MANAGED_CALL, MANAGED_CALL_UP, UNREAD }

    /** The audio mode now. IN_CALL is the carrier's. */
    enum class Mode { IN_COMMUNICATION, IN_CALL_OR_NORMAL, UNREAD }

    /** An app uid's call-voice capture, from the recorder's live recording configurations. */
    enum class AppVoiceCapture { LIVE, ABSENT, UNREAD }

    enum class Decision { HOLD, START }

    /** What the start does with a [Decision]. */
    enum class Action { HOLD_FOR_RECHECK, START_NOW }

    /**
     * The table of §5.4. Only "no managed call + in-communication + an app's call-voice capture live" holds; every unread, every
     * managed call, every carrier mode and every absent capture starts. A hold is a bet that this is not a carrier call, so it
     * needs all three signals READ and agreeing.
     */
    fun decide(telecom: Telecom, mode: Mode, capture: AppVoiceCapture): Decision = when {
        telecom == Telecom.UNREAD -> Decision.START
        telecom == Telecom.MANAGED_CALL_UP -> Decision.START
        mode != Mode.IN_COMMUNICATION -> Decision.START
        capture == AppVoiceCapture.LIVE -> Decision.HOLD
        else -> Decision.START
    }

    /** The carrier capture is never delayed while [ENFORCED] is false: the verdict is only said. */
    fun action(decision: Decision, enforced: Boolean = ENFORCED): Action =
        if (enforced && decision == Decision.HOLD) Action.HOLD_FOR_RECHECK else Action.START_NOW
}
