/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.system.health.OemReturnFact

/**
 * The recorder's side of the spent-cap notice (BabApps #533, design D2, review GP-M3): when the day cap of phone-kill returns is spent the app
 * stays dead, so the recorder (shell or root uid) posts the notice itself with `cmd notification post`. The app registers its own localized
 * text through the diagnostic dump while it is alive; until then, or after a recorder restart, an English text is used. It is posted as the
 * shell package: the wording therefore names CallVault in the text.
 */
internal object OemCapNotice {

    private const val CMD = "/system/bin/cmd"
    private const val TAG_NAME = "cv_oem_cap"
    private const val TIMEOUT_MS = 3_000L
    private const val MAX_TEXT = 600
    private const val SEPARATOR = '\u0001'

    private const val DEFAULT_TITLE = "Your phone closed CallVault"
    private const val DEFAULT_TEXT = "The phone closed CallVault again. CallVault brought itself back 6 times today and will not bring itself back again today, " +
        "so calls can be missed until you open CallVault."

    @Volatile private var registered: Pair<String, String>? = null

    /** The localized title and text the app registered (arg: title, a control character, text), or null for anything not that shape. */
    fun register(arg: String?): String {
        val parts = arg?.split(SEPARATOR, limit = 2)
        if (parts == null || parts.size != 2) return "bad"
        val title = parts[0].trim()
        val text = parts[1].trim()
        if (title.isEmpty() || text.isEmpty() || title.length > MAX_TEXT || text.length > MAX_TEXT) return "bad"
        registered = title to text
        return "ok"
    }

    /** The command that posts the notice. The words go as separate arguments (no shell, so no quoting). */
    fun command(title: String, text: String): Array<String> = arrayOf(CMD, "notification", "post", "-v", "-t", title, TAG_NAME, text)

    /**
     * `cmd notification post` exits 0 even when the system then drops the notification (the Shell app's notifications blocked). With `-v` it
     * looks the record up and prints `posted:`; a missing record prints `warning: couldn't find`. Only a clean exit WITH that line is posted.
     */
    fun verdictOf(exitCode: Int?, timedOut: Boolean, output: String?): IdleDeathReturn.CapTold = when {
        timedOut || exitCode != 0 -> IdleDeathReturn.CapTold.NOT_POSTED_EXIT
        output == null || !output.contains("posted:") || output.contains("couldn't find") -> IdleDeathReturn.CapTold.NOT_POSTED_UNCONFIRMED
        else -> IdleDeathReturn.CapTold.POSTED
    }

    /** Posts the notice; POSTED only when the command exited 0 inside its bound. */
    fun post(): IdleDeathReturn.CapTold {
        val (title, text) = registered ?: (DEFAULT_TITLE to DEFAULT_TEXT)
        return try {
            val outcome = BoundedProcess.run(command(title, text), TIMEOUT_MS) { it.bufferedReader().readText() }
            verdictOf(outcome.exitCode, outcome.timedOut, outcome.value)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            IdleDeathReturn.CapTold.NOT_POSTED_NOT_RUN
        } catch (e: java.io.IOException) {
            IdleDeathReturn.CapTold.NOT_POSTED_NOT_RUN
        }
    }

    /** The dump answers this recorder gives for the notice and the fact. */
    fun answer(key: String, arg: String?, nowMs: Long, processAgeMs: Long): String? = when (key) {
        OemReturnFact.DUMP_KEY -> OemReturnFact.encode(IdleDeathReturn.fact(nowMs, processAgeMs))
        OemReturnFact.CAP_TEXT_KEY -> register(arg)
        else -> null
    }

    internal fun forgetForTest() {
        registered = null
    }
}
