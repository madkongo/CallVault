/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/** What the foreground app was when Wireless debugging went off. */
enum class ForegroundAtOff { SETTINGS, OTHER_APP, UNREADABLE }

/**
 * Decides whether a Wireless debugging switch-off that sits near a Wi-Fi link change is Android's or the user's (audit #10,
 * owner rule: never override a switch the USER set).
 *
 * A link change alone is not enough: the user can tap the switch off within seconds of a roam. So the link change only
 * counts when the user was demonstrably not in Settings. Settings in front is the user's. An unreadable foreground counts as
 * Android's only when nobody could have been tapping: screen off or device locked.
 */
object LinkChangeAttribution {
    fun androidDidIt(linkChangeNearOff: Boolean, foreground: ForegroundAtOff, screenOn: Boolean, unlocked: Boolean): Boolean = when {
        !linkChangeNearOff -> false
        foreground == ForegroundAtOff.SETTINGS -> false
        foreground == ForegroundAtOff.OTHER_APP -> true
        else -> !(screenOn && unlocked)
    }

    fun isSettingsPackage(pkg: String?): Boolean =
        pkg != null && (pkg in KNOWN_SETTINGS || pkg.endsWith(".settings"))

    fun classify(pkg: String?): ForegroundAtOff = when {
        pkg.isNullOrBlank() -> ForegroundAtOff.UNREADABLE
        isSettingsPackage(pkg) -> ForegroundAtOff.SETTINGS
        else -> ForegroundAtOff.OTHER_APP
    }

    /** The package of the top resumed activity in `dumpsys activity activities` output, or null. */
    fun topPackageFromDumpsys(dump: String?): String? {
        if (dump.isNullOrBlank()) return null
        val line = dump.lineSequence().firstOrNull { it.contains("topResumedActivity") || it.contains("mResumedActivity") } ?: return null
        return TOP_RE.find(line)?.groupValues?.get(1)
    }

    private val TOP_RE = Regex("""u\d+\s+([\w.]+)/""")
    private val KNOWN_SETTINGS = setOf(
        "com.android.settings", "com.google.android.settings", "com.samsung.android.settings",
        "com.oplus.settings", "com.coloros.settings", "com.miui.settings", "com.android.settings.intelligence",
        "com.android.systemui",
    )
}
