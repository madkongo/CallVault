/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import com.baba.callvault.system.health.AppStopHistory.AppStart
import com.baba.callvault.system.health.AppStopHistory.ExitRecord
import com.baba.callvault.system.health.OemKillNotice.Kill

/**
 * Whether a call that CallVault never heard fell in a stretch the PHONE had closed the app (BabApps #533, design 4): the card then says so instead of
 * the blurred "by you, the phone or another app". Without Android's start history the answer is "unknown", never a claim: a kill the keep-alive
 * restarted within seconds would otherwise be blamed for a call it did not cost.
 */
object OemKillCovering {

    /** The wake for a call starts the app's process shortly before the call is logged; a start this close is that wake. */
    private const val WAKE_SLACK_MS = 10L * 60 * 1000

    /** The same kill's second record (a restart racing it). */
    private const val SAME_KILL_MS = 5_000L

    fun coveringKill(exits: List<ExitRecord>, starts: List<AppStart>, callAtMillis: Long, packageName: String): Kill? {
        if (starts.isEmpty()) return null
        val kill = OemKillNotice.consider(exits, packageName).filter { it.atMillis <= callAtMillis }.maxByOrNull { it.atMillis } ?: return null
        // Another exit of the main process after it: the app had come back and ended again, so this kill is not what covers the call.
        val other = exits.any { it.processName == packageName && it.atMillis > kill.atMillis + SAME_KILL_MS && it.atMillis <= callAtMillis }
        if (other) return null
        val cameBack = starts.any { it.atWallMillis > kill.atMillis && it.atWallMillis < callAtMillis - WAKE_SLACK_MS }
        return if (cameBack) null else kill
    }
}
