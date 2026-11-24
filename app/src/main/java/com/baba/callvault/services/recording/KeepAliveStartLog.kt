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
import com.baba.callvault.utils.AppLogger

/**
 * The always-on lines about the keep-alive's foreground start (BabApps #421): a skip at app start and a refusal go to the
 * transport timeline (reports have it with debug logging off) with the REAL exemption state, thinned so a phone that
 * refuses on every wake does not fill the file.
 */
internal object KeepAliveStartLog {

    private const val QUIET_MS = 60_000L
    private val lastAt = HashMap<String, Long>()

    /** Owned by this object, lives with the process: the timeline write is a file append and must not run on Main. */
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "cv-keepalive-start-log").apply { isDaemon = true } }

    /** The structured line: what was refused, by what, and the real exemption state (no text patching). */
    internal fun line(cause: Throwable, batteryExempt: Boolean?): String =
        ("keep-alive start refused: ${cause.javaClass.simpleName}: ${cause.message ?: "no message"} batteryExempt=${batteryExempt ?: "unknown"}")
            .replace(Regex("[\\r\\n]+"), " ")

    fun refused(context: Context, cause: Throwable, batteryExempt: Boolean?, now: Long = System.currentTimeMillis()) {
        val text = line(cause, batteryExempt)
        AppLogger.w("CV:KeepAliveStart", text)
        val quiet = synchronized(lastAt) {
            val last = lastAt["refused"]
            if (last != null && now - last < QUIET_MS) true else { lastAt["refused"] = now; false }
        }
        if (!quiet) runCatching { writer.execute { runCatching { TransportTimeline.event(context, text) } } }
    }

    /** Test hook: waits until the queued timeline writes are done. */
    internal fun drainForTest() { writer.submit {}.get() }

    fun forgetForTest() = synchronized(lastAt) { lastAt.clear() }
}
