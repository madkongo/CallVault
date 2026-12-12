/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MicHealLines

/**
 * What the recorder still holds, as its own books say (BabApps #414): the captures registered for an in-place release
 * ([StrayCaptureRegistry]), whether the daemon still holds a handoff record, and how many captures the open/close ledger
 * ([CaptureAudit]) believes are open. Answered over the existing `diagnosticDump` call, so it needs no new binder method
 * and a recorder from an older build simply does not answer (the app then logs "unknown", it does not guess).
 *
 * The app reads it after a call ends. With no microphone op running but a count above zero, a capture leaked without its
 * op (the op was stopped, the record was never released): other apps record silence until it is released.
 */
internal data class HeldCapturesFact(val registry: Int, val handoff: Boolean, val audit: Int) {
    /** What the in-place release can free: the registered captures plus the held handoff record. [audit] is for the log only. */
    val strayCount: Int get() = registry + (if (handoff) 1 else 0)

    fun encode(): String = "registry=$registry;handoff=$handoff;audit=$audit"

    /** One readable fragment for the always-on log. */
    fun describe(): String = "$strayCount (registry $registry, held handoff record $handoff, audit ledger $audit)"

    /** [describe] as a typed fragment (BabApps #484 R3B): the same words, from the typed fields. */
    fun line(): SafeLine = SafeLine.of(MicHealLines.HC_FACT, Arg.count(strayCount), Arg.count(registry), Arg.flag(handoff), Arg.count(audit))

    companion object {
        const val DUMP_KEY = "held_captures"

        /** The fact, or null when [line] is missing or not ours: unknown is never read as zero. */
        fun decode(line: String?): HeldCapturesFact? {
            if (line.isNullOrBlank()) return null
            return runCatching {
                val kv = line.trim().split(";").associate { it.substringBefore("=") to it.substringAfter("=", "") }
                val handoff = when (kv.getValue("handoff")) { "true" -> true; "false" -> false; else -> return null }
                HeldCapturesFact(kv.getValue("registry").toInt(), handoff, kv.getValue("audit").toInt())
            }.getOrNull()
        }
    }
}
