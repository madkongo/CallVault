/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.encoder

/**
 * The recorder's own word on whether a capture's file was finished (BabApps #432, §2c): one line in captureDiagnostics,
 * `finish: id=<session> state=FINALISED|UNFINALISED|FAILED mux=ok|threw|none eos=ok|no|none`.
 *
 * - UNFINALISED: the encoder is still finishing the file (its thread outlived the stop's joins); a later read may change.
 * - FINALISED: the encoder is done and the muxer stop returned; [Reading.confirmed] also needs the tail to have reached EOS.
 * - FAILED: the encoder is done but the muxer stop threw (or never started): the trailer was not written.
 * - No line at all: an older recorder. The app reads that as UNKNOWN, never as finished.
 *
 * Shared by both processes; pure, so both sides are tested on the JVM.
 */
object FinishLine {
    enum class State { FINALISED, UNFINALISED, FAILED }

    data class Reading(val id: Long, val state: State, val muxOk: Boolean?, val eosOk: Boolean?) {
        /** The only reading the app may call a finished file. */
        val confirmed: Boolean get() = state == State.FINALISED && muxOk == true && eosOk == true
    }

    private const val PREFIX = "finish:"

    fun line(id: Long, state: State, muxOk: Boolean?, eosOk: Boolean?): String =
        "$PREFIX id=$id state=${state.name} mux=${word(muxOk, "threw")} eos=${word(eosOk, "no")}"

    private fun word(v: Boolean?, no: String) = when (v) { true -> "ok"; false -> no; null -> "none" }

    private val pattern = Regex("""^finish: id=(\d+) state=(FINALISED|UNFINALISED|FAILED) mux=(ok|threw|none) eos=(ok|no|none)\s*$""")

    /** The last finish line in [text]; null when there is none or it does not parse (read as an older recorder). */
    fun parse(text: String?): Reading? {
        if (text.isNullOrBlank()) return null
        val m = text.lineSequence().map { it.trim() }.filter { it.startsWith(PREFIX) }.lastOrNull()?.let { pattern.find(it) }
            ?: return null
        val id = m.groupValues[1].toLongOrNull() ?: return null
        return Reading(id, State.valueOf(m.groupValues[2]), flag(m.groupValues[3]), flag(m.groupValues[4]))
    }

    private fun flag(w: String): Boolean? = when (w) { "ok" -> true; "none" -> null; else -> false }
}
