/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.concurrent.atomic.AtomicInteger

/**
 * What the recorder refused or held back for trust reasons, since it started (W3-G13 §3.5). Counts and words only: no caller, no package, no
 * key. Read by the app through the `security_last` diagnostic dump and written to its always-on log by the existing dump reader.
 */
internal object SecurityLast {
    const val DUMP_KEY = "security_last"
    const val HOST_PID_KEY = "host_pid"

    private val refusedTx = AtomicInteger()
    private val timedOutTx = AtomicInteger()
    private val refusedDelivery = AtomicInteger()
    private val deliveryHeld = AtomicInteger()

    fun noteRefusedTransaction() = refusedTx.incrementAndGet()
    fun noteTimedOutTransaction() = timedOutTx.incrementAndGet()
    fun noteRefusedDelivery() = refusedDelivery.incrementAndGet()
    fun noteDeliveryHeld() = deliveryHeld.incrementAndGet()

    /** `v1;refusedTx=<n>;timedOutTx=<n>;refusedDelivery=<n>;deliveryHeld=<n>;clientApp=<known|unknown|unread>` */
    fun encode(policy: RecorderClientPolicy): String {
        val app = when {
            policy.knownAppId != null -> "known"
            policy.unreadableAllowed -> "unread"
            else -> "unknown"
        }
        return "v1;refusedTx=${refusedTx.get()};timedOutTx=${timedOutTx.get()};refusedDelivery=${refusedDelivery.get()};deliveryHeld=${deliveryHeld.get()};clientApp=$app"
    }

    internal fun forgetForTest() {
        refusedTx.set(0); timedOutTx.set(0); refusedDelivery.set(0); deliveryHeld.set(0)
    }
}
