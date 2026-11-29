/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines

/**
 * Rules for the quick look at a connect port that runs when `adb_wifi_enabled` reads off or absent, before
 * anything is written (C115, GitHub #40).
 *
 * On Android 17 the read can be 0 to an app while Wireless debugging is on, and the enable write needs a
 * grant CallVault only receives after its first connect — so trusting the read deadlocked a Pixel 7. The
 * look never writes the switch and never records ownership of it, so a user who really switched Wireless
 * debugging off gets the same outcome as before: nothing answers, and the existing enable logic (with its
 * user-off rules) runs.
 */
internal object ConnectBeforeEnable {
    private const val LOOPBACK = "127.0.0.1"

    /** How long the look waits for `_adb-tls-connect` before giving up. */
    const val LOOK_MDNS_MS = 2_000L

    /**
     * A stopped adbd answers nothing, and Wireless debugging serves nothing without Wi-Fi, so in both there is
     * nothing to look for and the 2 s of mDNS would only delay the failure that follows.
     */
    fun shouldLook(adbd: AdbdState, wifi: WifiState): Boolean =
        adbd != AdbdState.STOPPED && wifi != WifiState.NOT_CONNECTED

    /** Loopback first; the address mDNS resolved only as a fallback, and only when it differs. */
    fun hostsToTry(mdnsHost: String?, hostOnly: Boolean = false): List<String> {
        val resolved = mdnsHost?.takeIf { it.isNotBlank() && it != LOOPBACK }
        // Nothing listens on loopback for this port (Q10): dialling it again would only spend the budget.
        if (hostOnly && resolved != null) return listOf(resolved)
        return listOfNotNull(LOOPBACK, resolved)
    }

    /**
     * One connect budget for the whole look, shared by every host (M3): two 8 s handshakes in a row would hold
     * the connect lock for 16 s on top of the mDNS window.
     */
    const val CONNECT_BUDGET_MS = 8_000L

    /** After an mDNS look found nothing, it is not repeated for this long in the same Wi-Fi session (M2). */
    const val MDNS_MISS_RETRY_MS = 5 * 60_000L

    /**
     * Dials [hostsToTry] in order, each with whatever is left of [totalBudgetMs]; returns the host that connected, or
     * null. [connect] gets the host and its budget. The resolved address is only ever one mDNS accepted, and
     * [MdnsServiceVerdict] drops any that is not one of this phone's own addresses (L2).
     */
    fun tryHosts(
        mdnsHost: String?,
        port: Int,
        totalBudgetMs: Long,
        now: () -> Long,
        connect: (host: String, budgetMs: Long) -> Boolean,
        /** Nothing listens on loopback for [port]: only [mdnsHost] is dialled (Q10, N2-034). */
        hostOnly: Boolean = false,
        /** The cause to put after a "did not complete" line (the one the caller just recorded), or null for the line alone. */
        cause: (() -> SafeLine)? = null,
        log: (SafeLine) -> Unit,
    ): String? {
        val startedAt = now()
        for (host in hostsToTry(mdnsHost, hostOnly)) {
            val left = totalBudgetMs - (now() - startedAt)
            if (left <= 0) {
                log(SafeLine.of(AdbLines.CBE_BUDGET, Arg.ms(totalBudgetMs), Arg.port(port)))
                return null
            }
            if (connect(host, left)) return host
            log(
                if (cause == null) SafeLine.of(AdbLines.CBE_NOT_COMPLETE, Arg.port(port))
                else SafeLine.of(AdbLines.CBE_NOT_COMPLETE_CAUSE, Arg.port(port), Arg.line(cause())),
            )
        }
        return null
    }

    /** How a cancellable look-connect-settle sequence ended (review C130 fix round). */
    enum class Step { LOOK_MISS, CANCELLED_BEFORE_CONNECT, CONNECT_FAILED, CONNECTED_CANCELLED, CONNECTED }

    /**
     * The look, the connect, the settle sleep and the grant/recording step, asking [isCancelled] before the connect,
     * before the settle sleep and before the finishing step. A cancel after the connect succeeded keeps the connection
     * (the call's bring-up reuses it) and skips the rest, so the connect lock is released at once.
     */
    fun <F : Any> runCancellable(
        isCancelled: () -> Boolean,
        look: () -> F?,
        connect: (F) -> Boolean,
        settle: () -> Unit,
        finish: () -> Unit,
    ): Step {
        val found = look() ?: return Step.LOOK_MISS
        if (isCancelled()) return Step.CANCELLED_BEFORE_CONNECT
        if (!connect(found)) return Step.CONNECT_FAILED
        if (isCancelled()) return Step.CONNECTED_CANCELLED
        settle()
        if (isCancelled()) return Step.CONNECTED_CANCELLED
        finish()
        return Step.CONNECTED
    }
}
