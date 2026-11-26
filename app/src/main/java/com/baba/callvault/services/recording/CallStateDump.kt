/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

/**
 * The telephony registry's call-slot lines (`dumpsys telephony.registry | grep -E 'm(Foreground|Background|Ringing)CallState'`),
 * parsed into one state per phone (BabApps #432, N2-101). A held call on the OP9 reads foreground 0 and background 2, so the
 * foreground slot alone calls it "not held".
 */
object CallStateDump {

    /** `PreciseCallState` values, copied because the class is hidden from apps. */
    const val IDLE = 0
    const val ACTIVE = 1
    const val HOLDING = 2

    data class PhoneCallState(val fg: Int, val bg: Int, val ringing: Int)

    private val FOREGROUND = Regex("""mForegroundCallState=(-?\d+)""")
    private val BACKGROUND = Regex("""mBackgroundCallState=(-?\d+)""")
    private val RINGING = Regex("""mRingingCallState=(-?\d+)""")

    /**
     * One state per phone, paired by order of appearance. Null when nothing parses or the foreground and background counts
     * differ (unknown, never "not held"). A dump with no ringing lines reads ringing as idle.
     */
    fun parse(text: String?): List<PhoneCallState>? {
        if (text.isNullOrBlank()) return null
        val fg = FOREGROUND.findAll(text).map { it.groupValues[1].toInt() }.toList()
        val bg = BACKGROUND.findAll(text).map { it.groupValues[1].toInt() }.toList()
        val ringing = RINGING.findAll(text).map { it.groupValues[1].toInt() }.toList()
        if (fg.isEmpty() || fg.size != bg.size) return null
        if (ringing.isNotEmpty() && ringing.size != fg.size) return null
        return fg.indices.map { PhoneCallState(fg = fg[it], bg = bg[it], ringing = ringing.getOrElse(it) { IDLE }) }
    }
}
