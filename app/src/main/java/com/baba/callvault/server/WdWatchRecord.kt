/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * One record of the recorder's own watch of Wireless debugging (BabApps #454, G04-A round 6): FACTS only, no verdict. No names, numbers or SSIDs.
 * Versioned line: `v1;seq;boot;kind;value;wallAt=<ms>;el=<ms>;focus;adbmgr;ours;app;shutdown;mode`. The key `wallAt=` is one the app's log redactor leaves alone.
 *
 *  - [kind]: START (the recorder began watching: any earlier stretch is a coverage break), HEARTBEAT (still watching), CHANGE (the value changed),
 *    BREAK (reads failed for a while; unknown, never a change);
 *  - [value]: Wireless debugging as last read successfully (1, 0). A "could not read" is never written as a value: a value outside 0..1 is read as a break;
 *  - [focus]: `shade`, `asleep`, `locked`, `na`, or what the package in front was, decided by the recorder in process (BabApps #484 A2): `pkg:devsettings` (it answers
 *    the developer-settings intent), `pkg:other`, or `pkg:unknown` (the query failed: never a "no"). An older record holds `pkg:<8 hex of a hash>`, which the app still
 *    compares with the hashes of the packages that answer the intent;
 *  - [adbmgr]: `net` when AdbDebuggingManager's own "Network disconnected" line was logged near the change, `none`, or `na`;
 *  - [ours]: the recorder wrote this value itself a moment ago; [appAlive]: the app's process was running; [shutdown]: `sys.shutdown.requested` was set;
 *  - [mode]: how the watch hears changes: `observer` or `poll`.
 */
data class WdWatchRecord(
    val seq: Long,
    val boot: Int,
    val kind: Kind,
    val value: Int,
    val wallAt: Long,
    val elapsed: Long,
    val focus: String = "na",
    val adbmgr: String = "na",
    val ours: Boolean = false,
    val appAlive: Boolean = false,
    val shutdown: Boolean = false,
    val mode: String = "observer",
) {
    /** BREAK: the recorder could not read the switch for a while (or its read allowance ran out): whatever happened then is unknown. Never a change. */
    enum class Kind { START, HEARTBEAT, CHANGE, BREAK }

    fun encode(): String = listOf(
        VERSION, seq, boot, kind.name, value, "wallAt=$wallAt", "el=$elapsed", focus, adbmgr, flag(ours), flag(appAlive), flag(shutdown), mode,
    ).joinToString(";")

    companion object {
        const val VERSION = "v1"

        /** The focus tokens the recorder decides itself (§3.2): the package in front answers the developer-settings intent, does not, or could not be told. */
        const val FOCUS_DEVSETTINGS = "pkg:devsettings"
        const val FOCUS_OTHER = "pkg:other"
        const val FOCUS_UNKNOWN = "pkg:unknown"
        private fun flag(b: Boolean) = if (b) "1" else "0"

        /** `pkg:<8 hex of SHA-256 of the package>`: the focus without a package name. */
        fun focusPackage(pkg: String): String =
            "pkg:" + java.security.MessageDigest.getInstance("SHA-256").digest(pkg.toByteArray()).take(4).joinToString("") { "%02x".format(it) }

        /** A line of another version, or a damaged one, is not a record: null. */
        fun parse(line: String?): WdWatchRecord? {
            val p = line?.trim()?.split(';') ?: return null
            if (p.size != 13 || p[0] != VERSION) return null
            val kind = Kind.entries.firstOrNull { it.name == p[3] } ?: return null
            if (!p[5].startsWith("wallAt=") || !p[6].startsWith("el=")) return null
            return WdWatchRecord(
                seq = p[1].toLongOrNull() ?: return null,
                boot = p[2].toIntOrNull() ?: return null,
                kind = kind,
                value = p[4].toIntOrNull() ?: return null,
                wallAt = p[5].removePrefix("wallAt=").toLongOrNull() ?: return null,
                elapsed = p[6].removePrefix("el=").toLongOrNull() ?: return null,
                focus = p[7], adbmgr = p[8], ours = p[9] == "1", appAlive = p[10] == "1", shutdown = p[11] == "1", mode = p[12],
            )
        }

        /** The answer's first line: `v1;H;boot;lastSeq;mode`. An answer without one (null, empty: an older recorder) is "unknown". */
        fun header(boot: Int, lastSeq: Long, mode: String) = "$VERSION;H;$boot;$lastSeq;$mode"

        class Header(val boot: Int, val lastSeq: Long, val mode: String)

        fun parseHeader(line: String?): Header? {
            val p = line?.trim()?.split(';') ?: return null
            if (p.size != 5 || p[0] != VERSION || p[1] != "H") return null
            return Header(p[2].toIntOrNull() ?: return null, p[3].toLongOrNull() ?: return null, p[4])
        }
    }
}
