/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.os.Build
import com.baba.callvault.system.health.SilentFailureNotifier

/** What the "turn it on" notification asks, by what is known about the switch. */
enum class WdAsk {
    /** The shell read says it is off. */
    SWITCH_ON,

    /** Nothing could read it: say "check", never "turn on" (it may be on already). */
    CHECK,

    /** A stuck adbd needs the switch cycled. */
    CYCLE,
}

/** Says, once per build, that Android now controls the debugging switches. Shown only where CallVault's behaviour changed because of it. */
object AdbWriteBlockNotice {
    private const val KEY_TOLD = "told_fingerprint"
    private val lock = Any()

    fun wasTold(context: Context, fingerprint: String = Build.FINGERPRINT): Boolean =
        AdbWriteBlockStore.prefs(context).getString(KEY_TOLD, null) == fingerprint

    /** Remembered with commit(). Only a notice that was really shown is marked. */
    fun markTold(context: Context, fingerprint: String = Build.FINGERPRINT) {
        AdbWriteBlockStore.prefs(context).edit().putString(KEY_TOLD, fingerprint).commit()
    }

    /** Posts with [post] unless this build was told already; marked told only when the post worked. True when posted now. */
    fun tellOnce(context: Context, post: () -> Boolean, fingerprint: String = Build.FINGERPRINT): Boolean = synchronized(lock) {
        if (wasTold(context, fingerprint)) return false
        val posted = post()
        if (posted) markTold(context, fingerprint)
        posted
    }

    /** "Android now controls Wireless debugging; CallVault leaves it on", once per build. */
    fun tellOnce(context: Context) {
        tellOnce(context, post = { SilentFailureNotifier.noteWirelessDebuggingWriteBlocked(context.applicationContext) })
    }

    /** The request to the user, with a tap that opens the Wireless-debugging row. Re-posting the same one is quiet. */
    fun askToSwitchOn(context: Context, kind: WdAsk) {
        // BabApps #538: "check it" (the state could not be read) is not proof of anything at boot; inside the start-up window it is held and
        // re-judged at the end, when the state is read again. "Turn it on" (the shell read says OFF) and "cycle it" are proven and never held.
        if (kind == WdAsk.CHECK &&
            com.baba.callvault.services.boot.StartupWindow.gate(context, com.baba.callvault.services.boot.StartupWindowPolicy.Held.WD_CHECK, null, "WD_CHECK").held
        ) return
        SilentFailureNotifier.askToSwitchWirelessDebuggingOn(context.applicationContext, kind)
    }
}
