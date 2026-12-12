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
 * key. Read by the app once per held binder ([onDaemonReady]: the `security_last` diagnostic dump, parsed by [parse]) and written to its always-on log as one typed line, [com.baba.callvault.system.diagnostics.TrustLog.securityLast].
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

    /** How many of a kind happened, said as a word so the always-on line carries no number (nothing to redact, nothing to sum). */
    enum class Band(override val logKey: String) : com.baba.callvault.utils.safelog.LogKeyed { NONE("none"), SOME("some") }

    /** What the app reads back from the recorder's `security_last` answer (§3.5). */
    data class Summary(
        val refusedTransactions: Band,
        val identityTimeouts: Band,
        val refusedDeliveries: Band,
        val heldDeliveries: Band,
        val clientApp: ClientApp,
    )

    enum class ClientApp(override val logKey: String) : com.baba.callvault.utils.safelog.LogKeyed { KNOWN("known"), UNKNOWN("unknown"), UNREAD("unread") }

    /** The answer of [encode], or null for text that is not it (an older recorder, a damaged answer): nothing is guessed. */
    fun parse(text: String?): Summary? {
        val parts = text?.split(';') ?: return null
        if (parts.firstOrNull() != "v1") return null
        val map = parts.drop(1).mapNotNull { p -> p.indexOf('=').takeIf { it > 0 }?.let { p.substring(0, it) to p.substring(it + 1) } }.toMap()
        fun band(key: String): Band? = map[key]?.toIntOrNull()?.takeIf { it >= 0 }?.let { if (it == 0) Band.NONE else Band.SOME }
        val app = when (map["clientApp"]) { "known" -> ClientApp.KNOWN; "unknown" -> ClientApp.UNKNOWN; "unread" -> ClientApp.UNREAD; else -> return null }
        return Summary(band("refusedTx") ?: return null, band("timedOutTx") ?: return null, band("refusedDelivery") ?: return null, band("deliveryHeld") ?: return null, app)
    }

    internal fun forgetForTest() {
        refusedTx.set(0); timedOutTx.set(0); refusedDelivery.set(0); deliveryHeld.set(0)
    }
}
