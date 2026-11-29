/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The recorder's one battery allow-list write as the shell (BabApps #421): `cmd deviceidle whitelist +<own package>`.
 * The package is the recorder's own, fixed on its side of the binder; the app cannot name another. Nothing is written
 * while a recording is running.
 */
internal object BatteryAllowListWrite {

    /** The words of the recorder's answers (the app's RecorderSaid reads them back into closed words): one source, so the two cannot drift. */
    const val NOT_A_PACKAGE = "not a package name"
    const val DID_NOT_RUN = "the command did not run or did not finish"
    const val ADDED = "Added:"
    const val EXIT_WORD = "exit"

    private val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    /** Checks, then runs [exec] (exit code and output, or null when it did not run or finish); answers like [DebuggingSettingWrite]; an accepted write is `ok: <the shell's own line>` so the app can log what the shell said. */
    fun run(packageName: String, busyReason: () -> String?, exec: (String) -> Pair<Int, String>?): String {
        if (!PACKAGE_NAME.matches(packageName)) return "${DebuggingSettingWrite.REFUSED}: $NOT_A_PACKAGE"
        busyReason()?.let { return "${DebuggingSettingWrite.REFUSED_CALL_PREFIX} ($it)" }
        val result = try {
            exec(packageName)
        } catch (e: Exception) {
            return "${DebuggingSettingWrite.FAILED}: ${e.javaClass.simpleName}: ${e.message}"
        } ?: return "${DebuggingSettingWrite.FAILED}: $DID_NOT_RUN"
        val (code, output) = result
        val text = output.trim()
        return if (code == 0 && text.startsWith(ADDED)) "${DebuggingSettingWrite.OK}: ${text.lineSequence().first().take(120)}"
        else "${DebuggingSettingWrite.FAILED}: $EXIT_WORD $code: $text"
    }
}
