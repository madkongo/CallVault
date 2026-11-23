/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import java.util.concurrent.atomic.AtomicReference

/**
 * A blocking call (a binder transaction, a shell round trip) with a deadline that really bounds (BabApps #407): the work
 * runs on its own daemon thread, the caller waits at most [capMs], and on a timeout [onTimeout] closes what the work holds
 * and the thread is interrupted. A timed-out binder call cannot be cancelled, but it can no longer hold the caller.
 * One of the "blocking reader with a timeout and a join" threads of docs/dev-notes/threading-policy.md (2).
 */
internal object BoundedCall {

    /** The work's result, or null when it threw, returned null, or did not finish within [capMs]. */
    fun <T : Any> run(name: String, capMs: Long, onTimeout: () -> Unit = {}, work: () -> T?): T? {
        val result = AtomicReference<T?>(null)
        val worker = Thread { runCatching { result.set(work()) } }.apply { isDaemon = true; this.name = name }
        worker.start()
        worker.join(capMs)
        if (worker.isAlive) {
            runCatching(onTimeout)
            worker.interrupt()
            return null
        }
        return result.get()
    }
}
