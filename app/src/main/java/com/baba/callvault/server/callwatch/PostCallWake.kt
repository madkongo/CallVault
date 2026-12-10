/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

/**
 * After a watch session stops (design §5.5): hand the binder to the app now, then at +5 min and +30 min on elapsed time, until the app's
 * process exists. Nothing is shown by the recorder (D3). One short-lived thread per stopped session.
 */
object PostCallWake {
    private val DELAYS_MS = longArrayOf(0L, 5L * 60 * 1_000, 30L * 60 * 1_000)

    fun schedule(log: CallWatchLog, appRunning: () -> Boolean) {
        Thread({
            val t0 = android.os.SystemClock.elapsedRealtime()
            for ((i, at) in DELAYS_MS.withIndex()) {
                val wait = t0 + at - android.os.SystemClock.elapsedRealtime()
                if (wait > 0) runCatching { Thread.sleep(wait) }
                if (appRunning()) { log.add("CW_WAKE n=$i app=running"); return@Thread }
                val ok = runCatching { com.baba.callvault.server.AppStartBinderSender.wakeAppForWatch() }.getOrDefault(false)
                log.add("CW_WAKE n=$i delivered=${if (ok) 1 else 0}")
            }
        }, "cv-callwatch-wake").apply { isDaemon = true; start() }
    }
}
