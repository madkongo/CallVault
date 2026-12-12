/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * What `takeOverCapture` answers (G02-D2, BabApps #400, design W5-G02-D2 r3.1 §3.3). A closed list: the app logs the code as
 * it is, and nothing but a code and two small numbers ever crosses.
 */
enum class TakeoverCode {
    /** The recorder opened a new capture and is streaming it into the two pipes. */
    TAKEN,

    /** The call token was 0 (R5-M2): the app never sends it, so this is a bug on the app side. */
    REFUSED_NO_TOKEN,

    /** No handoff is open: it was stopped, or never delivered. */
    REFUSED_NOT_OPEN,

    /** This call's one takeover was already spent (the token matches). */
    REFUSED_ALREADY,

    /** A recording or an app-call capture is running, or another takeover is. */
    REFUSED_OTHER_CAPTURE,

    /** Another takeover (or a stray release) held the takeover lock for the whole bound (N1): nothing was done. */
    REFUSED_BUSY,

    /** The handoff was stopped while this takeover ran. */
    REFUSED_STOPPED,

    /** The open finished after its call ended and a new call began (R5-M1): the record was disposed by its own thread. */
    REFUSED_LATE_OPEN,

    /** The audio mode says no call is up. */
    REFUSED_NO_CALL,

    /** The audio mode could not be read, so "no call" is not known (never read as a call). */
    REFUSED_MODE_UNKNOWN,

    /** An argument did not make sense (a null PFD, no rate, no channels). */
    REFUSED_BAD_ARGS,

    /** The old input could not be proven released within the bound; nothing was opened (the detail says which way). */
    RELEASE_UNPROVEN,

    /** No capture could be opened (stereo and mono). */
    OPEN_FAILED,

    /** The open (a record built and started in audioserver) did not return within its bound: nothing was installed, the late record is disposed when it comes. */
    OPEN_TIMEOUT,

    /** The call token was made before the previous call's delivery: a late ask of an earlier call, never to be served against the current one (r2 Kotlin M3). */
    REFUSED_STALE_CALL,

    /** A record opened but would not start. */
    START_FAILED,

    /** Anything unexpected inside the takeover; the record, if any, was disposed. */
    ERROR,
}

/**
 * The one-line answer, `v1;CODE` plus `;rate=R;ch=C` for TAKEN and `;why=WORD` for an unproven release.
 * [parse] gives null for anything it does not know, and the app then treats the reply as UNKNOWN (never as TAKEN).
 */
data class TakeoverReply(val code: TakeoverCode, val rate: Int = 0, val channels: Int = 0, val why: ProofCode? = null) {

    fun encode(): String = buildString {
        append(VERSION).append(';').append(code.name)
        if (code == TakeoverCode.TAKEN) append(";rate=").append(rate).append(";ch=").append(channels)
        if (why != null) append(";why=").append(why.name)
    }

    companion object {
        const val VERSION = "v1"
        private const val MAX_LEN = 80

        fun parse(text: String?): TakeoverReply? {
            if (text == null || text.length > MAX_LEN) return null
            val parts = text.split(';')
            if (parts.size < 2 || parts[0] != VERSION) return null
            val code = TakeoverCode.entries.firstOrNull { it.name == parts[1] } ?: return null
            var rate = 0
            var channels = 0
            var why: ProofCode? = null
            for (p in parts.drop(2)) {
                val kv = p.split('=', limit = 2)
                if (kv.size != 2) return null
                when (kv[0]) {
                    "rate" -> rate = kv[1].toIntOrNull() ?: return null
                    "ch" -> channels = kv[1].toIntOrNull() ?: return null
                    "why" -> why = ProofCode.entries.firstOrNull { it.name == kv[1] } ?: return null
                    else -> return null
                }
            }
            if (code == TakeoverCode.TAKEN && (rate !in 8_000..192_000 || channels !in 1..2)) return null
            return TakeoverReply(code, rate, channels, why)
        }

        fun refused(code: TakeoverCode, why: ProofCode? = null) = TakeoverReply(code, why = why)
    }
}

/** Why a release could not be proven (design §3.6). */
enum class ProofCode { STILL_LISTED, UNPARSEABLE, READ_TIMEOUT }
