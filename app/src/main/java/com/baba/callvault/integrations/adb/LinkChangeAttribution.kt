/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/** The screen state read at the instant a Wireless debugging switch-off was seen. */
data class OffMoment(val atMs: Long, val screenOffOrLocked: Boolean)

/** Who switched Wireless debugging off, as far as the evidence goes. */
enum class OffAttribution {
    /** Android did it (a real Wi-Fi network change just before, and nobody could have been tapping). */
    ANDROID,

    /** The user's, or not provably anyone else's: the default. CallVault never switches it back on against this. */
    USER,

    /** A real network change was nearby but the user could have been tapping: stays the user's until they say otherwise. */
    ASK_USER,
}

/**
 * Audit #10, owner rule: never override a switch the user set. A Quick Settings tile, adb, Tasker or an OEM settings app
 * all look like "another app in front", so the foreground app proves nothing about who tapped. The only thing that does is
 * that nobody could have: the screen was off or the device locked at the moment of the off, AND a real Wi-Fi network change
 * (the network lost, a new network, a new access point; not an IP, DNS or IPv6 refresh) came at most [REAL_CHANGE_WINDOW_MS]
 * before it. Everything else is the user's; with the screen on and a real change nearby the user is asked.
 */
object LinkChangeAttribution {
    /** 📐 chosen, not measured: Android writes the switch off within about a second of its own "Wi-Fi changed" handling. */
    const val REAL_CHANGE_WINDOW_MS = 1_000L

    fun decide(screenOffOrLockedAtOff: Boolean, realNetworkChangeBeforeOff: Boolean): OffAttribution = when {
        !realNetworkChangeBeforeOff -> OffAttribution.USER
        screenOffOrLockedAtOff -> OffAttribution.ANDROID
        else -> OffAttribution.ASK_USER
    }
}
