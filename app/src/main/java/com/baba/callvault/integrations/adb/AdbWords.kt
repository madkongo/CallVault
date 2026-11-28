/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines

/**
 * The closed words of the transport lines (BabApps #484 F0c): each reading the timeline and the USB-off snapshot keep as text
 * is looked up here, and anything outside the list reads `<other>`, so no caller text reaches a line.
 */
internal object AdbWords {

    fun word(t: AdbLines): Arg = Arg.line(SafeLine.of(t))

    fun onOff(b: Boolean): Arg = word(if (b) AdbLines.WORD_ON else AdbLines.WORD_OFF)

    /** `on` / `off`, or `?` for an unknown screen. */
    fun screen(text: String): Arg =
        word(
            when (text) {
                "on" -> AdbLines.WORD_ON
                "off" -> AdbLines.WORD_OFF
                else -> AdbLines.WORD_QUESTION
            },
        )

    /** The shell read of USB debugging as UsbDebuggingShellRead.describe prints it. */
    fun shellRead(text: String): Arg = word(
        when (text) {
            "on" -> AdbLines.WORD_ON
            "off" -> AdbLines.WORD_OFF
            "on(r1)" -> AdbLines.SHELL_ON_R1
            "skip" -> AdbLines.SHELL_SKIP
            "?" -> AdbLines.WORD_QUESTION
            "?(no recorder)" -> AdbLines.SHELL_NO_RECORDER
            "?(failed)" -> AdbLines.SHELL_FAILED
            "?(switch changed)" -> AdbLines.SHELL_SWITCH_CHANGED
            "?(dropped: switch changed mid-read)" -> AdbLines.SHELL_DROPPED
            "?(stale)" -> AdbLines.SHELL_STALE
            else -> AdbLines.WORD_OTHER
        },
    )

    /** A constant of [E] by name (`ON`, `CONNECTED`), else `<other>`. */
    inline fun <reified E : Enum<E>> named(text: String): Arg =
        enumValues<E>().firstOrNull { it.name == text }?.let { Arg.code(it) } ?: word(AdbLines.WORD_OTHER)

    /** `absent`, or the setting's number. */
    fun chargingAdb(text: String): Arg =
        if (text == "absent") word(AdbLines.WORD_ABSENT) else text.toIntOrNull()?.let { Arg.status(it) } ?: word(AdbLines.WORD_OTHER)

    /** The USB_STATE broadcast's flags and gadget functions, comma separated (`connected,configured,mtp,adb`), or `?`. */
    fun usbState(text: String): Arg {
        if (text == "?" || text.isEmpty()) return word(AdbLines.WORD_QUESTION)
        return Arg.list(
            text.split(',').map {
                when (it) {
                    "connected" -> word(AdbLines.USB_STATE_CONNECTED)
                    "configured" -> word(AdbLines.USB_STATE_CONFIGURED)
                    "host_connected" -> word(AdbLines.USB_STATE_HOST_CONNECTED)
                    "unlocked" -> word(AdbLines.USB_STATE_UNLOCKED)
                    else -> Arg.usbFunctions(it)
                }
            },
            ListSep.COMMA_TIGHT,
        )
    }

    fun power(text: String): Arg = word(
        when (text) {
            "battery" -> AdbLines.USB_POWER_BATTERY
            "ac" -> AdbLines.USB_POWER_AC
            "usb" -> AdbLines.USB_POWER_USB
            "wireless" -> AdbLines.USB_POWER_WIRELESS
            "?" -> AdbLines.WORD_QUESTION
            else -> AdbLines.WORD_OTHER
        },
    )
}
