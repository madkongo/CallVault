/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.content.Context
import com.baba.callvault.R
import com.baba.callvault.system.health.OemKillNotice.Kill
import com.baba.callvault.system.health.OemKillNotice.Variant
import com.baba.callvault.system.LocalizedContext

/** The one notification of [OemKillNotice] (BabApps #533): id 4754, the warning channel, a tap opens the status card on Home. */
object OemKillNotifier {

    /** Free until now; the next after 4753. Listed in the uniqueness guard through [ALL_IDS]. */
    internal const val ID_OEM_KILL = 4754

    internal val ALL_IDS = listOf(ID_OEM_KILL)

    /** Returns whether the system took it (false without the notification permission). */
    fun post(context: Context, variant: Variant, kill: Kill, killsLastDay: Int): Boolean {
        val words = LocalizedContext.of(context)
        val text = when (variant) {
            Variant.CAPPED -> words.getString(R.string.oem_kill_capped, killsLastDay)
            // BabApps #558: a Recents clean is the user's Clear all or swipe; the notification names it like the card does.
            else -> if (kill.cause is OemKillText.ExitCause.OemGesture) words.getString(R.string.oem_kill_notif_recents) else when (variant) {
                Variant.CLOSED_UNCONFIRMED -> words.getString(R.string.oem_kill_notif_unconfirmed)
                else -> words.getString(R.string.oem_kill_notif_text)
            }
        }
        return SilentFailureNotifier.post(context, id = ID_OEM_KILL, title = words.getString(R.string.oem_kill_title), text = text)
    }
}
