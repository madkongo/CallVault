/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import java.util.concurrent.TimeUnit

/**
 * The damper of a flapping condition (BabApps #597, design r2 §3.8). A loss (or an unmet start) within [SHORT_RUN_MS] of the run's
 * start adds one short loss; a run that held that long starts the count again. The held run's trigger then waits 0, 0, 1, 2, 4,
 * 8, 16, 30, 30 ... minutes, on top of its condition.
 *
 * 📐 A charger plugged and unplugged every 5 s for an hour: losses at 0, 0, 1, 3, 7, 15, 31 and 61 min, so 8 restarts in the
 * first hour and 2 an hour after (r2 §3.10).
 */
object ConditionDamper {

    val SHORT_RUN_MS: Long = TimeUnit.MINUTES.toMillis(5)

    /** The delay doubles from the third short loss in a row ... */
    private const val FREE_LOSSES = 2

    /** ... and stops at 30 minutes. */
    private const val MAX_DELAY_MINUTES = 30L

    /** The count the next run carries after a loss [ranMs] into this run, which carried [shortLosses]. */
    fun next(shortLosses: Int, ranMs: Long): Int = if (ranMs >= SHORT_RUN_MS) 0 else shortLosses.coerceAtLeast(0) + 1

    /** The trigger's delay for a run that carries [shortLosses]. */
    fun delayMs(shortLosses: Int): Long {
        val doublings = shortLosses - FREE_LOSSES - 1
        if (doublings < 0) return 0L
        val minutes = if (doublings >= Long.SIZE_BITS - 2) MAX_DELAY_MINUTES else minOf(1L shl doublings, MAX_DELAY_MINUTES)
        return TimeUnit.MINUTES.toMillis(minutes)
    }
}
