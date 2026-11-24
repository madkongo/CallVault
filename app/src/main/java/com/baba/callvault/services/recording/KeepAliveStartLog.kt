/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.services.call.ForegroundStartGuard
import com.baba.callvault.utils.AppLogger

/**
 * The always-on lines about the keep-alive's foreground start (BabApps #421): a skip at app start and a refusal go to the
 * transport timeline (reports have it with debug logging off) with the REAL exemption state, thinned so a phone that
 * refuses on every wake does not fill the file.
 */
internal object KeepAliveStartLog {

    private const val QUIET_MS = 60_000L
    private val lastAt = HashMap<String, Long>()

    fun skippedAtAppStart(context: Context, importance: Int?, batteryExempt: Boolean?, now: Long = System.currentTimeMillis()) =
        say(context, "skip", now, "keep-alive start at app start left to the starting component (importance=${importance ?: "?"} batteryExempt=${batteryExempt ?: "?"})")

    fun refused(context: Context, cause: Throwable, batteryExempt: Boolean?, now: Long = System.currentTimeMillis()) =
        say(context, "refused", now, ForegroundStartGuard.describe("keep-alive start", cause, batteryExempt = batteryExempt ?: false)
            .replace("batteryExempt=${batteryExempt ?: false}", "batteryExempt=${batteryExempt ?: "unknown"}"))

    private fun say(context: Context, kind: String, now: Long, line: String) {
        AppLogger.w("CV:KeepAliveStart", line)
        val quiet = synchronized(lastAt) {
            val last = lastAt[kind]
            if (last != null && now - last < QUIET_MS) true else { lastAt[kind] = now; false }
        }
        if (!quiet) runCatching { TransportTimeline.event(context, line) }
    }

    fun forgetForTest() = synchronized(lastAt) { lastAt.clear() }
}
