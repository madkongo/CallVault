/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.net

/**
 * The OK on a network whose key cannot be read (G13-A r3, BabApps #443; security r2): ONE send, now, and nothing kept.
 *
 * - In memory only: never in prefs, the database or a work request, so a process death, a retry or a later run finds nothing.
 * - Valid [VALID_MS] after the OK, bound to the exact origin (`host:port`) and to the private/public class the dialog showed.
 * - Claimed by the first send that asks for it ([claim]); the claiming send keeps it for its own requests (the policy holds it),
 *   and [finish] ends it when that run ends, whatever the result. A second send, or a retry, finds it spent.
 * - [holds] tells the worker that this recording's run is the one-run send, so a failure ends FAILED with its own cause
 *   instead of being retried later (a retry would run on a network nobody asked about).
 */
class OneRunToken(private val clock: () -> Long = System::currentTimeMillis) {

    private class Grant(val origin: String, val isPrivate: Boolean, val name: String, val expiresAt: Long, var claimed: Boolean)

    private var current: Grant? = null

    /** The user's OK for [name]'s send to [origin], given while the address was [isPrivate]. Replaces any earlier one. */
    @Synchronized
    fun grant(origin: String, isPrivate: Boolean, name: String) {
        current = Grant(origin, isPrivate, name, clock() + VALID_MS, claimed = false)
    }

    /** True once, for [name]'s send to [origin] that is [isPrivate] now, inside the valid time (security r3 LOW-D: only that recording). Anything else leaves the token as it is. */
    @Synchronized
    fun claim(origin: String, isPrivate: Boolean, name: String?): Boolean {
        val g = current ?: return false
        if (g.claimed || clock() > g.expiresAt || g.origin != origin || g.isPrivate != isPrivate || g.name != name) return false
        g.claimed = true
        return true
    }

    /** True while [name]'s one-run send is granted or running. */
    @Synchronized
    fun holds(name: String): Boolean = current?.name == name

    /** [name]'s run ended (any result): nothing is left to claim or continue. */
    @Synchronized
    fun finish(name: String) {
        if (current?.name == name) current = null
    }

    companion object {
        const val VALID_MS = 60_000L
    }
}

/** The process-wide token. */
object HttpOneRun {
    val token = OneRunToken()
}
