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

        /** The first word of the recorder's answer. A different version (an older recorder's) is read as no answer. */
        const val WIRE_VERSION = "v2"

        private fun fields(wire: String?): Map<String, String>? {
            if (wire.isNullOrBlank()) return null
            val parts = wire.trim().split(';')
            if (parts.firstOrNull() != WIRE_VERSION) return null
            return parts.drop(1).mapNotNull { p -> p.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
        }

        /** "h@sec,h@sec" as (hash, seconds) pairs; empty for "none"; null for "na" or a missing field. */
        private fun events(value: String?): List<Pair<String, Long>>? {
            if (value == null || value == "na") return null
            if (value == "none") return emptyList()
            return value.split(',').mapNotNull { e -> e.split('@').takeIf { it.size == 2 }?.let { p -> p[1].toLongOrNull()?.let { p[0] to it } } }
        }

        /**
         * The recorder's one-line answer as three verdicts. [screenAsleep] is the app's own read at the change (true = screen off, false = on and unlocked, null = not known or locked-but-awake); [settingsPackages] are the
         * packages that answer the developer-settings intent, so "Settings in front" is a probe and not a brand list; [own] says which connects and commands
         * were CallVault's own. A field that is missing or "na" is [Probe.UNAVAILABLE]: network evidence comes only from the measured system-log line.
         */
        fun parse(wire: String?, screenAsleep: Boolean?, settingsPackages: Set<String>, own: OwnAdbView = OwnAdbView.NONE): WdEvidence {
            val f = fields(wire) ?: return ABSENT
            val network = when (f["adbmgr"]) {
                "net" -> Probe.YES
                "none" -> Probe.NO
                else -> Probe.UNAVAILABLE
            }
            val conn = events(f["conn"])?.let { list -> list.any { (h, sec) -> !(h != "-" && h == own.keyHash) && !own.connectNear(sec * 1000) } }
            val cmd = events(f["cmd"])?.let { list -> list.any { (h, sec) -> !own.command(h, sec * 1000) } }
            val proc = when (f["proc"]) { "foreign" -> true; "none" -> false; else -> null }
            val shizuku = when (f["shizuku"]) { "changed" -> true; "none" -> false; else -> null }
            val facts = listOf(conn, cmd, proc, shizuku)
            val thirdParty = when {
                facts.any { it == true } -> Probe.YES
                facts.all { it == false } -> Probe.NO
                else -> Probe.UNAVAILABLE
            }
            val focus = f["focus"]
            val surface = when {
                screenAsleep == true || focus == "asleep" -> Probe.NO
                // Awake and LOCKED is not proof the user is away: a Quick Settings tile may toggle from the lock-screen shade (📐 unmeasured). Unknown, so asked.
                focus == "locked" -> Probe.UNAVAILABLE
                screenAsleep == null || focus == null || focus == "na" -> Probe.UNAVAILABLE
                // No package answers the developer-settings intent (the query failed or found nothing): "not Settings" cannot be said, so it is unknown, not "no".
                focus.startsWith("pkg:") && settingsPackages.isEmpty() -> Probe.UNAVAILABLE
                focus == "shade" || (focus.startsWith("pkg:") && focus.removePrefix("pkg:") in settingsPackages) -> Probe.YES
                else -> Probe.NO
            }
            return WdEvidence(network, thirdParty, surface)
        }

        /** The verdicts as words for the always-on line (enum names only). */
        fun describe(e: WdEvidence): String = "network=${e.networkChange} thirdParty=${e.thirdParty} userSurface=${e.userSurface}"
    }
}

/** What CallVault itself sent, as the evidence parser needs it (a seam so the parser is tested without the live record). */
class OwnAdbView(val keyHash: String?, val connectNear: (Long) -> Boolean, val command: (String, Long) -> Boolean) {
    companion object {
        /** Nothing is ours: every connect and command in the answer is foreign. */
        val NONE = OwnAdbView(null, { false }, { _, _ -> false })

        /** The live record of our own connects and commands, and our key. */
        fun live(context: android.content.Context) = OwnAdbView(OwnAdbTraffic.ownKeyHash(context), OwnAdbTraffic::isOwnConnectNear, OwnAdbTraffic::isOwnCommand)
    }
}
