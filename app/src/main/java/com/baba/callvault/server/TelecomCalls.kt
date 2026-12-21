/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The live calls Telecom lists, read from `dumpsys telecom` in the recorder (G03-A, BabApps #433 §2.2).
 *
 * The grammar is the one measured by E0 (2026-11-26) on SDK 30, 31, 34, 35, 36 and 37 with a managed GSM call:
 * `mCalls:` followed by one `[Call id=TC@N, state=S, tpac=ComponentInfo{pkg/cls}, <account>, ...]` line per call. What
 * varies between those versions (the account token `***` or `1`, a trailing `voip=`, the indentation, header lines above
 * `mCalls:`) is never read. The owner of a call is its `tpac` package: the app itself for a self-managed call and
 * `com.android.phone` for a carrier call. A self-managed call line does carry `prop=[ self_mng]` (measured on cv-a14 and
 * cv-a17, fixtures/g03a); it is not read, so the parser works whether or not a build prints it. SDK 34 may still show a
 * self-managed call DIALING after the app made it ACTIVE: every state but DISCONNECTED/DISCONNECTING/ABORTED is live.
 *
 * The dump holds phone numbers. Only package names and states leave this object; the text is never logged.
 */
internal object TelecomCalls {

    /**
     * [selfManaged]: the line's `prop=[…]` holds `self_mng` (true) or not (false); null when the line prints no `prop=` word (BabApps #579 D6:
     * the judge then falls back to "not the telephony package"). Read by its own optional match, so a line without it parses as before.
     * [wifi]: the same list holds `wifi` (Connection.PROPERTY_WIFI: the call runs over Wi-Fi; `prop=[HD wifi]` measured on the OP9's VoWiFi call), null when
     * there is no `prop=` word (BabApps #695).
     */
    data class Call(val pkg: String, val state: String, val selfManaged: Boolean? = null, val wifi: Boolean? = null) {
        /** CallsManager's ONGOING_CALL_STATES, the states `isInCall` counts (design F3): never NEW, CONNECTING or SELECT_PHONE_ACCOUNT. */
        val ongoing: Boolean get() = state in ONGOING
    }

    sealed class Result {
        /** At least one live call, owner and state. */
        data class Read(val calls: List<Call>) : Result()

        /** `mCalls:` was found and lists no live call. */
        object Empty : Result() { override fun toString() = "Empty" }

        /** No dump, no `mCalls:` line, or a call line in a shape this parser does not know. Never "no call". */
        object Unread : Result() { override fun toString() = "Unread" }
    }

    /** [formatMismatch]: a call line was there but did not match; the caller says so once per recorder process. */
    data class Parsed(val result: Result, val formatMismatch: Boolean)

    private val SECTION = Regex("""^\s*mCalls:\s*$""")
    private val CALL_LINE = Regex("""\[Call id=(TC@\d+), state=([A-Z_]+), tpac=ComponentInfo\{([^/}]+)/""")
    private const val CALL_MARK = "[Call id="

    /** States in which a call is over. Every other state (ACTIVE, RINGING, DIALING, CONNECTING, ON_HOLD, NEW, ...) is live. */
    private val ENDED = setOf("DISCONNECTED", "DISCONNECTING", "ABORTED")

    /** AOSP android-11.0.0_r1 CallsManager.java:237 ONGOING_CALL_STATES, read not run (BabApps #579 design F3). */
    private val ONGOING = setOf("DIALING", "PULLING", "ACTIVE", "ON_HOLD", "RINGING", "SIMULATED_RINGING", "ANSWERED")

    /** The line's property list; optional, never part of [CALL_LINE]. */
    private val PROPS = Regex("""prop=\[([^\]]*)\]""")

    private fun hasProp(line: String, word: String): Boolean? =
        PROPS.find(line)?.groupValues?.get(1)?.split(' ')?.any { it == word }

    /** The raw property words of every ongoing carrier (not self-managed) call line (BabApps #695 review r1). Never logged as text: the caller maps them to a closed set. */
    fun carrierPropWords(dump: String?): List<String> {
        val lines = dump?.lines() ?: return emptyList()
        val start = lines.indexOfFirst { SECTION.matches(it) }.takeIf { it >= 0 } ?: return emptyList()
        return lines.subList(start + 1, lines.size).filter { it.isNotBlank() }.takeWhile { it.contains(CALL_MARK) }
            .filter { line -> CALL_LINE.find(line)?.groupValues?.get(2) in ONGOING && hasProp(line, "self_mng") == false }
            .flatMap { line -> PROPS.find(line)?.groupValues?.get(1)?.split(' ').orEmpty() }
            .filter { it.isNotEmpty() }.distinct()
    }

    /**
     * The first line that is exactly `mCalls:` (any indentation), then every following line that holds `[Call id=`, up to
     * the first non-blank line that does not. A call line that does not match the measured shape makes the whole read
     * UNREAD: a half-understood list could hide the very call that should veto a skip.
     */
    fun parse(dump: String?): Parsed {
        if (dump.isNullOrEmpty()) return Parsed(Result.Unread, false)
        val lines = dump.lines()
        val start = lines.indexOfFirst { SECTION.matches(it) }
        if (start < 0) return Parsed(Result.Unread, false)
        val live = ArrayList<Call>()
        for (line in lines.subList(start + 1, lines.size)) {
            if (line.isBlank()) continue
            if (!line.contains(CALL_MARK)) break
            val m = CALL_LINE.find(line) ?: return Parsed(Result.Unread, true)
            val state = m.groupValues[2]
            if (state !in ENDED) live += Call(m.groupValues[3], state, hasProp(line, "self_mng"), hasProp(line, "wifi"))
        }
        return Parsed(if (live.isEmpty()) Result.Empty else Result.Read(live.distinct()), false)
    }
}
