/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

import android.os.IBinder

/**
 * Re-registration after `telephony.registry` died (review sf HIGH): one try 2 s after the death was not enough (the registry is often not
 * back yet), and nothing retried, so the watch stayed deaf until the app re-armed. Now: growing waits until LIVE, stopped by a disarm,
 * bounded (about 15 min in all); a give-up is logged and the dump keeps saying BROKEN, so the notice never claims coverage.
 */
object CallWatchReregister {
    val BACKOFF_MS = longArrayOf(2_000L, 5_000L, 15_000L, 30_000L, 60_000L, 120_000L, 300_000L, 600_000L)

    /** True once [attempt] answered LIVE; false when [wanted] went false (disarmed) or every wait was used. */
    fun run(attempt: () -> String, wanted: () -> Boolean, sleep: (Long) -> Unit, log: CallWatchLog): Boolean {
        for ((i, wait) in BACKOFF_MS.withIndex()) {
            sleep(wait)
            if (!wanted()) { log.add("CW_REG retry_stopped=disarmed n=$i"); return false }
            val state = runCatching { attempt() }.getOrElse { "FAILED(${it.javaClass.simpleName})" }
            if (state == "LIVE") { log.add("CW_REG retry_live n=${i + 1}"); return true }
            if (!wanted()) { log.add("CW_REG retry_stopped=disarmed n=${i + 1}"); return false }
            log.add("CW_REG retry n=${i + 1} state=${state.filter { it.isLetterOrDigit() || it == '(' || it == ')' || it == '_' }.take(32)}")
        }
        log.add("CW_REG gave_up n=${BACKOFF_MS.size}")
        return false
    }
}

/** One death link on the registry binder at a time (review sf HIGH): a new binder unlinks the old recipient; the same binder links once. */
class DeathLink {
    private var binder: IBinder? = null
    private var recipient: IBinder.DeathRecipient? = null

    @Synchronized
    fun link(b: IBinder, r: IBinder.DeathRecipient) {
        if (binder === b) return
        clear()
        b.linkToDeath(r, 0)
        binder = b
        recipient = r
    }

    /** Forgets the link (after the death, or before a new binder); unlinks when the old binder is still alive. */
    @Synchronized
    fun clear() {
        val b = binder; val r = recipient
        binder = null; recipient = null
        if (b != null && r != null) runCatching { b.unlinkToDeath(r, 0) }
    }
}
