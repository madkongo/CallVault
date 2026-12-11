/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/** Waits, boundedly, for the feeder threads to leave their read before their records are released under them. */
internal object FeederJoin {

    /**
     * Interrupts every thread and joins them within one shared [budgetMs]; returns how many were still alive. A feeder
     * blocked in an AudioRecord read cannot be interrupted, so the budget is what keeps stop() from waiting on it.
     */
    fun joinAll(threads: List<Thread>, budgetMs: Long): Int {
        threads.forEach { it.interrupt() }
        val deadline = System.nanoTime() + budgetMs * 1_000_000L
        for (t in threads) {
            val leftMs = (deadline - System.nanoTime()) / 1_000_000L
            if (leftMs <= 0) break
            try { t.join(leftMs) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
        }
        return threads.count { it.isAlive }
    }
}
