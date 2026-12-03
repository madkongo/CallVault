/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/**
 * The writers of the pairing clock that are not a hop (BabApps #496, round 2 H1): a new pairing starts the clock at its own time, and an app update
 * forgets the failure streaks of the old build.
 */
internal object PairingClockReset {
    /**
     * `pair()` worked: Android's entry for our key is new, so whatever the clock held (a read of the old entry included) is wrong. Stamped (a guess)
     * until the first read; the counters and the old notice start over. An open listener (the close count) is not forgotten.
     *
     * The one thing kept is evidence against the hop (round 3, H1): when the clock we held was set by a hop whose proof could not be read, the key
     * has expired since, and no hop failed or was skipped for its network in between, the hops did not keep it alive. That counts as an ineffective
     * hop, up to the cap, so the safety net works on phones where the time cannot be read.
     */
    fun onPaired(clock: PairingClock, nowWall: Long, limitMs: Long = PairingRefreshPolicy.ANDROID_DEFAULT_LIMIT_MS, clearNotice: () -> Unit) {
        val previous = clock.lastKeyAuthWall()
        val blamesHop = clock.source() == ClockSource.HOP_UNCONFIRMED && previous != null && nowWall >= previous + limitMs &&
            clock.failedHops() == 0 && clock.netSkips() == 0
        clock.setIneffectiveHops(if (blamesHop) minOf(clock.ineffectiveHops() + 1, PairingRefreshPolicy.INEFFECTIVE_LIMIT) else 0)
        clock.setLastKeyAuth(nowWall, ClockSource.STAMPED)
        clock.setFailedHops(0)
        clock.setNetSkips(0)
        clock.setNoticeFor(0L)
        clearNotice()
    }

    /** A new build may read or hop differently: the streaks that stopped the old one start over (round 3 L2). */
    fun onAppUpdated(clock: PairingClock) {
        clock.setIneffectiveHops(0)
        clock.setFailedHops(0)
        clock.setNetSkips(0)
    }
}
