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
import android.provider.Settings

/** Wireless debugging as best it can be known: a hidden read is not an "off". */
enum class WdState { ON, OFF, UNKNOWN }

/**
 * Which reading of Wireless debugging to believe, and whether an off is known not to be the user's (BabApps #407 review).
 *
 * On Android 17 QPR3 the app's own read of `adb_wifi_enabled` is redacted: it reads 0 whatever the truth. The shell's read
 * (the recorder's `setting_adb_wifi_enabled` dump) is true. Anything that decides on "it is off" (the observer, the release,
 * the enable gate, the shutdown hook) therefore asks the shell where the app's read can be redacted, and with no recorder to
 * ask the state is [WdState.UNKNOWN], never "off". The SDK level only chooses WHETHER TO ASK the shell; it gates nothing.
 *
 * "Proof": an automatic switch-on where the read can be redacted needs positive evidence that the last off was Android's or
 * ours ([recordOff]), because the observer's old rule "the user's off is the one nobody explains" cannot be trusted when its
 * readings were hidden. No record means no proof, so nothing switches it on against the user.
 */
object WirelessDebuggingReading {

    private const val SETTING = "adb_wifi_enabled"
    private const val KEY_NON_USER_OFF = "wd_off_non_user"

    /** Android 17: where the redaction was first seen. Used only to decide whether to ask the shell. */
    private const val ASK_SHELL_FROM_SDK = 37

    /** Pure: the state from the app's raw read (null = absent), whether it can be redacted, and the shell's read. */
    fun resolve(appRaw: Int?, redactable: Boolean, shell: Int?): WdState = when {
        appRaw == 1 -> WdState.ON
        !redactable -> WdState.OFF
        shell == 1 -> WdState.ON
        shell == 0 -> WdState.OFF
        else -> WdState.UNKNOWN
    }

    private fun appRaw(context: Context): Int? =
        if (AdbSettingsFault.isInjected(context)) 0 // the debug fault redacts the read as QPR3 does
        else runCatching { Settings.Global.getInt(context.contentResolver, SETTING) }.getOrNull()

    fun mayBeRedacted(context: Context): Boolean =
        AdbSettingsFault.isInjected(context) || appRaw(context) == null || Build.VERSION.SDK_INT >= ASK_SHELL_FROM_SDK

    fun state(context: Context): WdState {
        val raw = appRaw(context)
        val redactable = mayBeRedacted(context)
        val shell = if (redactable && raw != 1) ShutdownWdHook.readWdAsShell() else null
        return resolve(raw, redactable, shell)
    }

    /** True when an automatic switch-on has what it needs: a read that cannot lie, or proof the last off was not the user's. */
    fun userStateProven(context: Context): Boolean =
        !mayBeRedacted(context) || AdbWriteBlockStore.prefs(context).getBoolean(KEY_NON_USER_OFF, false)

    /** Written with commit(): it decides whether a switch may be turned on after a process kill. */
    fun recordOff(context: Context, nonUser: Boolean) {
        AdbWriteBlockStore.prefs(context).edit().putBoolean(KEY_NON_USER_OFF, nonUser).commit()
    }

    fun isProofOfNonUserOff(cause: WirelessDebuggingOffCause): Boolean = when (cause) {
        WirelessDebuggingOffCause.OURS,
        WirelessDebuggingOffCause.ANDROID_REFUSED,
        WirelessDebuggingOffCause.ANDROID_NO_WIFI,
        WirelessDebuggingOffCause.ANDROID_NETWORK_CHANGED,
        WirelessDebuggingOffCause.AFTER_OUR_ADBD_RESTART,
        WirelessDebuggingOffCause.ANDROID_REVERTED_AN_ON -> true
        else -> false
    }

    fun isProofOfNonUserOff(verdict: WirelessDebuggingSettledVerdict): Boolean = verdict != WirelessDebuggingSettledVerdict.USER
}
