/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/**
 * "Android refuses Wireless debugging on this network" (BaseConnect.WIRELESS_DEBUGGING_REFUSED), remembered so the
 * keep-alive stops trying until something that can change the answer happens (audit #14, review C130).
 *
 * Before this the keep-alive wrote the switch on, watched Android write it off again, and did the same a minute later,
 * for as long as the phone stayed on that network. The refusal is terminal until the network changes (a new network, a new
 * access point or a new IP: [identity] or [linkGeneration] differs) or the user acts (they switch Wireless debugging on, or
 * press something that asks for it: [clear]). Thread-safe.
 */
class WirelessDebuggingRefusalLatch {
    private var latched = false
    private var identity: String? = null
    private var generation = 0L

    @get:Synchronized
    val isLatched: Boolean get() = latched

    @Synchronized
    fun onRefused(identity: String?, linkGeneration: Long) {
        latched = true
        this.identity = identity
        this.generation = linkGeneration
    }

    /** True while the refusal still stands on the network it was seen on. */
    @Synchronized
    fun blocks(identity: String?, linkGeneration: Long): Boolean =
        latched && this.identity == identity && this.generation == linkGeneration

    /** Forgets the refusal; returns whether there was one. */
    @Synchronized
    fun clear(): Boolean {
        val was = latched
        latched = false
        identity = null
        return was
    }
}
