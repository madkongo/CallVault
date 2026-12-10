/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import com.baba.callvault.system.health.OemKillNotice.Decision
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines

/**
 * The always-on line for one phone-kill notice decision (BabApps #558): the exit reason, the cause, the variant, the text chosen, whether the
 * card is shown and why, and the battery state the text was chosen on. Pure; closed words and numbers only.
 */
object OemKillDecisionLog {

    /** The battery state as a closed word: [OemKillWording.batteryFree] true, false, or unread. */
    enum class BatteryFree { YES, NO, UNKNOWN }

    /** The card variant as a closed word, [NONE] when no card is shown. */
    enum class Shown { NONE }

    fun line(decision: Decision, text: OemKillWording.Text, batteryFree: Boolean?): SafeLine {
        val kill = decision.kill
        return SafeLine.of(
            SystemLines.OEM_NOTICE_DECISION,
            Arg.status(kill?.reason ?: 0),
            Arg.code(kill?.cause?.kind ?: OemKillText.CauseKind.UNKNOWN),
            Arg.code(kill?.cause?.let(OemKillText::featureOf) ?: OemKillText.Feature.NONE),
            Arg.code(decision.card ?: Shown.NONE),
            Arg.code(text),
            Arg.flag(decision.card != null),
            Arg.code(decision.why),
            Arg.code(word(batteryFree)),
        )
    }

    /** The line, or null when there was no kill to decide about (the plain "oem notice" line covers that start). */
    fun lineOrNull(decision: Decision, text: OemKillWording.Text, batteryFree: Boolean?): SafeLine? =
        if (decision.kill == null) null else line(decision, text, batteryFree)

    private fun word(free: Boolean?): BatteryFree = when (free) {
        true -> BatteryFree.YES
        false -> BatteryFree.NO
        null -> BatteryFree.UNKNOWN
    }
}
