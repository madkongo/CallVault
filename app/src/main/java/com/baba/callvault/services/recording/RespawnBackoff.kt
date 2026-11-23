/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

/**
 * How long after a respawn attempt the next one is held off, so a failing respawn does not retry on every screen-on.
 * Starts at [BASE_MS], doubles after every attempt that did not clear the indicator, up to [CAP_MS]; a clean heal resets it.
 */
class RespawnBackoff {
    /** Null until the first attempt: a sentinel such as Long.MIN_VALUE made `blockedUntil - now` overflow into a huge wait. */
    private var blockedUntilMs: Long? = null
    private var delayMs = BASE_MS

    @Synchronized
    fun isBlocked(nowMs: Long): Boolean = blockedUntilMs?.let { nowMs < it } ?: false

    @Synchronized
    fun remainingMs(nowMs: Long): Long = blockedUntilMs?.let { (it - nowMs).coerceAtLeast(0) } ?: 0L

    /** Any attempt starts a wait; one that did not clear the indicator makes the next wait twice as long. */
    @Synchronized
    fun noteAttempt(nowMs: Long, cleared: Boolean) {
        blockedUntilMs = nowMs + delayMs
        delayMs = if (cleared) BASE_MS else (delayMs * 2).coerceAtMost(CAP_MS)
    }

    companion object {
        const val BASE_MS = 10 * 60_000L
        const val CAP_MS = 2 * 60 * 60_000L
    }
}
