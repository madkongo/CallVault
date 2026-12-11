/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/**
 * Thinning for decision lines that repeat on every tick (BabApps #419): a line is written when the decision (with its
 * reason) at a decision point CHANGES, and again after [repeatAfterMs] so a long-lived decision is still inside the
 * timeline's rolling window. Unlike [TraceGate], which compares only with the previous line of any kind, each decision
 * point ([site]) is compared with its own last value, so two alternating sites cannot defeat it.
 */
class OnChangeLog(
    private val now: () -> Long,
    private val repeatAfterMs: Long = REPEAT_AFTER_MS,
) {
    private class Last(val value: String, val atMs: Long)

    private val last = HashMap<String, Last>()

    @Synchronized
    fun shouldLog(site: String, value: String): Boolean {
        val t = now()
        val before = last[site]
        if (before != null && before.value == value && t - before.atMs < repeatAfterMs) return false
        last[site] = Last(value, t)
        return true
    }

    @Synchronized
    fun forget() = last.clear()

    companion object {
        const val REPEAT_AFTER_MS = 30 * 60_000L
    }
}
