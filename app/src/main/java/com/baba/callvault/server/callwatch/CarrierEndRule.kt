/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

/**
 * When a watch session ends (design 2026-12-10 §5.5, r4 M2 and N-H2): after its call's IDLE (or the 30-minute backstop) the session is
 * ENDING and polled once a second on CARRIER signals only (the episode's telephony state, audio mode exactly 1 or 2, Telecom's managed
 * call state); a VoIP call never extends it. The 35 s quiet rule of the orphan stop, with two changes: a null signal is dropped from that
 * poll (never "up"), and when every signal is unreadable the session stops at a hard cap of 120 s. Every session also stops at 4 h.
 */
class CarrierEndRule(private val enteredAt: Long, private val startedAt: Long, val cause: Cause) {
    enum class Cause { IDLE, BACKSTOP }

    /** One poll's readings; null = unreadable. [telephonyUp] is the episode's own pushed state. */
    data class Poll(val now: Long, val telephonyUp: Boolean?, val audioModeUp: Boolean?, val telecomUp: Boolean?)

    sealed class Verdict {
        object Keep : Verdict()
        data class Stop(val cause: String, val quietS: Long, val confirm: String) : Verdict()
    }

    private var quietSince: Long? = null
    val nulls = IntArray(3)

    fun onPoll(p: Poll): Verdict {
        if (p.now - startedAt >= MAX_LEN_MS) return Verdict.Stop("max_len", quietS(p.now), "cap")
        val signals = listOf(p.telephonyUp, p.audioModeUp, p.telecomUp)
        signals.forEachIndexed { i, s -> if (s == null) nulls[i]++ }
        val readable = signals.filterNotNull()
        if (readable.isEmpty()) {
            quietSince = null
            return if (p.now - enteredAt >= UNREADABLE_CAP_MS) {
                Verdict.Stop(if (cause == Cause.IDLE) "cap_unreadable" else "backstop_unreadable", 0, "unknown")
            } else Verdict.Keep
        }
        if (readable.any { it }) {
            quietSince = null
            return Verdict.Keep
        }
        val since = quietSince ?: p.now.also { quietSince = it }
        return if (p.now - since >= QUIET_MS) Verdict.Stop(if (cause == Cause.IDLE) "idle" else "backstop", quietS(p.now), "quiet") else Verdict.Keep
    }

    private fun quietS(now: Long) = quietSince?.let { (now - it) / 1_000 } ?: 0

    fun nullsField(): String = listOf("phone", "mode", "telecom").mapIndexed { i, n -> "${n}_nulls=${nulls[i]}" }.joinToString(" ")

    companion object {
        /** The orphan stop's own quiet rule (OrphanSelfStop.QUIET_MS). */
        const val QUIET_MS = 35_000L
        const val UNREADABLE_CAP_MS = 120_000L
        const val BACKSTOP_MS = 30L * 60 * 1_000
        const val MAX_LEN_MS = 4L * 60 * 60 * 1_000
        const val POLL_MS = 1_000L

        /** Carrier modes only: RINGTONE (1) and IN_CALL (2); IN_COMMUNICATION (3, VoIP) is never "up". */
        fun modeUp(mode: Int?): Boolean? = mode?.let { it == 1 || it == 2 }
    }
}
