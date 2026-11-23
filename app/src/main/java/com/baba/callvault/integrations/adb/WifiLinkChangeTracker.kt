/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/** One Wi-Fi link change, and how far before the Wireless debugging switch-off it happened (negative: after it). */
data class LinkChangeEvidence(val kind: String, val msBeforeOff: Long) {
    override fun toString() = "$kind ${if (msBeforeOff >= 0) "${msBeforeOff}ms before" else "${-msBeforeOff}ms after"} the switch-off"
}

/**
 * Remembers when the Wi-Fi link last changed (network up or down, IP or link properties, or the access point when it can
 * be read), so a Wireless debugging switch-off can be attributed to Android rather than the user (audit #10, C99).
 *
 * A mesh roam keeps the SSID, and without the location permission the BSSID reads as hidden, so the network identity
 * alone cannot see it; Android nevertheless switches Wireless debugging off ("Detected wifi network change") and the
 * switch-off was blamed on the user. A switch-off with no link change around it stays the user's.
 * Thread-safe.
 */
class WifiLinkChangeTracker {
    private var lastAtMs = -1L
    private var lastKind = ""
    private var lastIdentity: String? = null
    private var changes = 0L

    /** How many link changes have been seen; differs between two looks when the link changed in between. */
    @get:Synchronized
    val generation: Long get() = changes

    @Synchronized
    fun note(nowMs: Long, kind: String) {
        lastAtMs = nowMs
        lastKind = kind
        changes++
    }

    /** A capabilities callback: counts as a link change only when the readable network identity differs from the last one. */
    @Synchronized
    fun noteIdentity(nowMs: Long, identity: String?) {
        val previous = lastIdentity
        lastIdentity = identity
        if (previous != null && identity != null && previous != identity) note(nowMs, "access point or network identity changed")
    }

    /** The link change that makes a switch-off at [offAtMs] Android's, or null when none is near it. */
    @Synchronized
    fun evidenceFor(offAtMs: Long): LinkChangeEvidence? {
        if (lastAtMs < 0) return null
        val before = offAtMs - lastAtMs
        return if (before <= LINK_CHANGE_WINDOW_MS && before >= -LINK_CHANGE_WINDOW_MS) LinkChangeEvidence(lastKind, before) else null
    }

    companion object {
        /** 📐 chosen, not measured: Android writes the switch off within about a second of its own "Wi-Fi changed" handling. Kept short on purpose: a user's own switch-off just after an unrelated link change must stay the user's. */
        const val LINK_CHANGE_WINDOW_MS = 5_000L
    }
}
