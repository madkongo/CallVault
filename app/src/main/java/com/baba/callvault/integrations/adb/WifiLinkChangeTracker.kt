/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/** One real Wi-Fi network change, and how long before the Wireless debugging switch-off it happened. */
data class LinkChangeEvidence(val kind: String, val msBeforeOff: Long) {
    override fun toString() = "$kind ${msBeforeOff}ms before the switch-off"
}

/**
 * Remembers real Wi-Fi network changes (a network lost or newly available, a new access point or network identity), so a
 * Wireless debugging switch-off can be attributed to Android (audit #10, C99), and counts changes of addresses or routes
 * so a remembered refusal can end (audit #14). Thread-safe.
 *
 * Only real changes are evidence. IP, DNS and IPv6 router-advertisement refreshes ([noteLinkProperties]) are not: they come
 * all the time and say nothing about who switched the setting. The first callbacks after registering are only a baseline.
 */
class WifiLinkChangeTracker {
    private var lastRealAtMs = -1L
    private var lastKind = ""
    private var lastIdentity: String? = null
    private var lastSignature: String? = null
    private var watchingSinceMs = -1L
    private var changes = 0L

    /** How many real changes have been seen; differs between two looks when the network changed in between. */
    @get:Synchronized
    val generation: Long get() = changes

    /** The callback was just registered: the replays of the current state in the next [INITIAL_CALLBACKS_MS] are not changes. */
    @Synchronized
    fun startWatching(nowMs: Long) {
        watchingSinceMs = nowMs
    }

    private fun inInitialWindow(nowMs: Long) = watchingSinceMs >= 0 && nowMs - watchingSinceMs < INITIAL_CALLBACKS_MS

    /** A real network change (lost, a new network, a new access point). */
    @Synchronized
    fun note(nowMs: Long, kind: String) {
        if (inInitialWindow(nowMs)) return
        lastRealAtMs = nowMs
        lastKind = kind
        changes++
    }

    /** A capabilities callback: a change only when the readable network identity differs from the last one. */
    @Synchronized
    fun noteIdentity(nowMs: Long, identity: String?) {
        val previous = lastIdentity
        lastIdentity = identity
        if (previous != null && identity != null && previous != identity) note(nowMs, "access point or network identity changed")
    }

    /** A link-properties callback: moves [generation] only when [signature] (addresses and routes) differs; never evidence. */
    @Synchronized
    fun noteLinkProperties(nowMs: Long, signature: String) {
        val previous = lastSignature
        lastSignature = signature
        if (previous == null || inInitialWindow(nowMs) || previous == signature) return
        changes++
    }

    /** The real change at most [LinkChangeAttribution.REAL_CHANGE_WINDOW_MS] before a switch-off at [offAtMs], or null. */
    @Synchronized
    fun evidenceFor(offAtMs: Long): LinkChangeEvidence? {
        if (lastRealAtMs < 0) return null
        val before = offAtMs - lastRealAtMs
        return if (before in 0..LinkChangeAttribution.REAL_CHANGE_WINDOW_MS) LinkChangeEvidence(lastKind, before) else null
    }

    companion object {
        const val INITIAL_CALLBACKS_MS = 2_000L
    }
}
