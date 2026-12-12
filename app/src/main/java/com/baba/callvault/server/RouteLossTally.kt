/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * BabApps #422, measure first: does the audio the direct capture loses (a speaker toggle dropped about 185 ms on an OP9) sit on a
 * ROUTE CHANGE? [RingOverrunLedger] counts lost audio from the clock and cannot tell a ring overrun from the HAL producing no frames while the
 * input route is reconfigured. This sets each routing-changed callback beside each NEW loss the ledger reveals: a loss within [NEAR_MS] after a route
 * change counts as "on a route change". If the field numbers say the loss sits on route changes, the fix is to pad the gap with silence so marks
 * stay aligned; if not, the ring is raised. Nothing here changes what is recorded.
 *
 * The callback thread only stamps ([noteRouteChange]); the reader thread reads ([noteNewLoss]); both fields are atomics.
 */
class RouteLossTally(private val nearMs: Long = NEAR_MS) {

    private val changes = AtomicInteger(0)
    private val lastChangeAtMs = AtomicLong(NEVER)
    /** New losses that showed up within [NEAR_MS] after a route change, and all others. Reader thread writes; read after it ended. */
    @Volatile var onRoute = 0; private set
    @Volatile var elsewhere = 0; private set

    /** The platform said the input route changed, at [nowMs] (a monotonic clock). Any thread. */
    fun noteRouteChange(nowMs: Long) {
        lastChangeAtMs.set(nowMs)
        changes.incrementAndGet()
    }

    /** The ledger revealed a NEW loss at [nowMs]. Reader thread only. */
    fun noteNewLoss(nowMs: Long) {
        val last = lastChangeAtMs.get()
        if (last != NEVER && nowMs - last in 0..nearMs) onRoute++ else elsewhere++
    }

    val routeChanges: Int get() = changes.get()

    companion object {
        /** A loss that first shows up within this long after a route change is put down to it. */
        const val NEAR_MS = 1_000L
        private const val NEVER = Long.MIN_VALUE
    }
}
