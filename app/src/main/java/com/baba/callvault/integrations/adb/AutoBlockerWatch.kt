/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.AppLogger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs the Samsung Auto Blocker checks (BabApps #418) off the main looper, one at a time: the notice commits a preference and the
 * shell read waits on a binder call. A request that arrives while one runs is not lost: the worker goes round once more, so the
 * last change is always looked at. Owner of its one short-lived thread: this class (threading-policy.md).
 */
class AutoBlockerWatch(private val work: () -> Unit) {

    private val running = AtomicBoolean(false)
    @Volatile private var again = false

    fun request() {
        again = true
        if (!running.compareAndSet(false, true)) return
        Thread {
            try {
                while (again) {
                    again = false
                    try { work() } catch (e: Exception) { AppLogger.w("CV:AutoBlockerWatch", "check failed: ${e.javaClass.simpleName}: ${e.message}") }
                }
            } finally {
                running.set(false)
                // A request that came between the last look and the release must not wait for the next tick.
                if (again) request()
            }
        }.apply { isDaemon = true; name = "cv-auto-blocker" }.start()
    }
}
