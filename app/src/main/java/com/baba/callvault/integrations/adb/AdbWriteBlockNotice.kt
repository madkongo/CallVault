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

/** Says, once per build, that Android now controls the debugging switches. Shown only where CallVault's behaviour changed because of it. */
object AdbWriteBlockNotice {
    private const val KEY_TOLD = "told_fingerprint"
    private val lock = Any()

    /** True the first time it is asked on a build; remembered with commit(). */
    fun shouldTell(context: Context, fingerprint: String = Build.FINGERPRINT): Boolean = synchronized(lock) {
        val prefs = AdbWriteBlockStore.prefs(context)
        if (prefs.getString(KEY_TOLD, null) == fingerprint) return false
        prefs.edit().putString(KEY_TOLD, fingerprint).commit()
        true
    }

    /** "Android now controls Wireless debugging; CallVault leaves it on", once per build. */
    fun tellOnce(context: Context) {
        if (shouldTell(context)) SilentFailureNotifier.noteWirelessDebuggingWriteBlocked(context.applicationContext)
    }

    /** "Turn on Wireless debugging", with a tap that opens its row. Re-posting the same one is quiet. */
    fun askToSwitchOn(context: Context) {
        SilentFailureNotifier.askToSwitchWirelessDebuggingOn(context.applicationContext)
    }
}
