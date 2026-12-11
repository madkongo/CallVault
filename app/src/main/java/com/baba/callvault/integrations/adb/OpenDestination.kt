/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.LogKeyed

/**
 * The service word of an ADB stream destination (`shell:ls` is [SHELL]), so the "adbd did not answer an open" line says WHICH kind of open
 * parked without carrying the command (BabApps #484 SJ1 round 2). The set is every word our own code opens (AdbShell: shell, exec, tcpip, usb,
 * localabstract; the scrcpy server socket is localabstract) plus the two the library offers (sync, reboot); any other prefix is [UNKNOWN].
 */
enum class OpenDestination(override val logKey: String) : LogKeyed {
    SHELL("shell"), EXEC("exec"), LOCALABSTRACT("localabstract"), TCPIP("tcpip"), USB("usb"), SYNC("sync"), REBOOT("reboot"), UNKNOWN("unknown");

    companion object {
        /** The word before the first `:`, matched exactly (lower case) against the closed list; anything else, or no colon, is [UNKNOWN]. */
        fun of(destination: String): OpenDestination {
            val colon = destination.indexOf(':')
            if (colon <= 0) return UNKNOWN
            val word = destination.substring(0, colon)
            return entries.firstOrNull { it != UNKNOWN && it.logKey == word } ?: UNKNOWN
        }
    }
}
