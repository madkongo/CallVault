/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.phone

/**
 * The rules of [PhoneRules.entries] that have a profile check, as closed words for the always-on log (BabApps #484 D2 round 2):
 * the ids are ours, so a change line names WHICH rule turned on or off (`Arg.code`), not just how many. A rule with no check can
 * never turn on, so it never needs a word; ProfileRuleTest keeps this list equal to the rules that have one.
 */
enum class ProfileRule(val id: String) {
    Q53("Q53"), Q54("Q54"), Q55("Q55"), Q56("Q56"), Q57("Q57"), Q70("Q70"), Q77("Q77");

    companion object {
        /** The word for a rule id, or null for an id this build does not know (a rule an older build stored). */
        fun of(id: String): ProfileRule? = entries.firstOrNull { it.id == id }
    }
}

/** The notification channels the profile asks about, as closed words for the always-on log (their ids are ours). */
enum class RelevantChannel(val channelId: String) {
    KEEP_ALIVE(com.baba.callvault.services.recording.DaemonKeepAliveService.CHANNEL_ID),
    SERVICE(com.baba.callvault.services.recording.RecordingNotificationHelper.CHANNEL_ID_SERVICE),
    ERROR(com.baba.callvault.services.recording.RecordingNotificationHelper.CHANNEL_ID_ERROR);

    companion object {
        fun of(channelId: String): RelevantChannel? = entries.firstOrNull { it.channelId == channelId }
    }
}
