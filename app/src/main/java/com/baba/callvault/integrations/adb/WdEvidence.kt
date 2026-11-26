/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/** What a probe found: present, known absent, or no answer (no recorder, an old recorder, a ROM that hides it). No answer is never "no". */
enum class Probe { YES, NO, UNAVAILABLE }

/**
 * What the live recorder saw around a change of Wireless debugging (BabApps #434, G04-A): three verdicts, each from probes that read as
 * the shell user. Only the verdicts are kept, never raw log text, contact names or SSIDs.
 *
 *  - [networkChange]: the Wi-Fi access point changed (a mesh roam) or the system's own AdbDebuggingManager logged a network change / disable;
 *  - [thirdParty]: an ADB TLS connect that is not ours, a shell-uid process that is not ours that has just started, or a Shizuku server
 *    that has just arrived or changed;
 *  - [userSurface]: the screen is on, unlocked, and Settings or the notification shade (the Quick Settings tile) has the focus.
 */
data class WdEvidence(val networkChange: Probe, val thirdParty: Probe, val userSurface: Probe) {
    /** Nothing answered: the change is held as UNKNOWN until a recorder can look back. */
    val isAbsent: Boolean get() = networkChange == Probe.UNAVAILABLE && thirdParty == Probe.UNAVAILABLE && userSurface == Probe.UNAVAILABLE

    companion object {
        val ABSENT = WdEvidence(Probe.UNAVAILABLE, Probe.UNAVAILABLE, Probe.UNAVAILABLE)

        /** The first word of the recorder's answer. A different version is read as no answer. */
        const val WIRE_VERSION = "v1"

        private fun fields(wire: String?): Map<String, String>? {
            if (wire.isNullOrBlank()) return null
            val parts = wire.trim().split(';')
            if (parts.firstOrNull() != WIRE_VERSION) return null
            return parts.drop(1).mapNotNull { p -> p.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
        }

        /** The access point's hash as the recorder read it, or null; kept by the caller to see a change at the next look. */
        fun bssidHashOf(wire: String?): String? = fields(wire)?.get("bssid")?.takeIf { it.isNotEmpty() && it != "na" }

        /**
         * The recorder's one-line answer as three verdicts. [previousBssidHash] is the access point of the last look (null if none or too old);
         * a different one now is a roam. [screenOffOrLocked] is the app's own read at the change (null = not known); [settingsPackages] are the
         * packages that answer the developer-settings intent, so "Settings in front" is a probe and not a brand list. A field that is missing
         * or "na" is [Probe.UNAVAILABLE].
         */
        fun parse(wire: String?, previousBssidHash: String?, screenOffOrLocked: Boolean?, settingsPackages: Set<String>): WdEvidence {
            val f = fields(wire) ?: return ABSENT
            val bssid = bssidHashOf(wire)
            val network = when {
                f["adbmgr"] == "net" -> Probe.YES
                previousBssidHash != null && bssid != null && bssid != previousBssidHash -> Probe.YES
                f["adbmgr"] == "none" && bssid != null && previousBssidHash != null -> Probe.NO
                else -> Probe.UNAVAILABLE
            }
            val third = listOf(f["tls"] to "foreign", f["proc"] to "foreign", f["shizuku"] to "changed")
            val thirdParty = when {
                third.any { (v, yes) -> v == yes } -> Probe.YES
                third.all { (v, _) -> v == "none" } -> Probe.NO
                else -> Probe.UNAVAILABLE
            }
            val focus = f["focus"]
            val onSettingsOrShade = focus == "shade" || (focus != null && focus.startsWith("pkg:") && focus.removePrefix("pkg:") in settingsPackages)
            val surface = when {
                screenOffOrLocked == true -> Probe.NO
                screenOffOrLocked == null || focus == null || focus == "na" -> Probe.UNAVAILABLE
                onSettingsOrShade -> Probe.YES
                else -> Probe.NO
            }
            return WdEvidence(network, thirdParty, surface)
        }

        /** The verdicts as words for the always-on line (enum names only). */
        fun describe(e: WdEvidence): String = "network=${e.networkChange} thirdParty=${e.thirdParty} userSurface=${e.userSurface}"
    }
}
