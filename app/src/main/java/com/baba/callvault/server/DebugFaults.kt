/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.BuildConfig

/**
 * Debug-only fault hooks for the finish path (BabApps #432 §0, checklist 9): the real code path, made to fail on purpose,
 * so the emulator runs can prove what a slow or broken encoder does to a call.
 *
 * Read from the system property `debug.cv.fault` (`adb shell setprop debug.cv.fault enc_slow_eos=8000,drain_abandon`), in
 * both the recorder (shell uid) and the app. A release build reads nothing: [current] returns [NONE] without touching the
 * property when [BuildConfig.DEBUG] is false, and R8 drops the rest.
 *
 * - enc_open_throw: the handoff encoder's open throws (the call must record direct instead).
 * - enc_slow_eos=<ms>: the encoder waits this long before its EOS (the direct finish then reads UNFINALISED, then late).
 * - enc_feed_stall=<ms>: the encoder input stalls this long once.
 * - drain_abandon: the handoff stop abandons the native final flush at once.
 * - attr_a12_fallback: reserved for G02-D (§5).
 */
object DebugFaults {
    enum class Fault(val key: String) {
        ENC_OPEN_THROW("enc_open_throw"),
        ENC_SLOW_EOS("enc_slow_eos"),
        ENC_FEED_STALL("enc_feed_stall"),
        DRAIN_ABANDON("drain_abandon"),
        ATTR_A12_FALLBACK("attr_a12_fallback"),
        ENC_OPEN_STALL("enc_open_stall"),
    }

    data class Set(val faults: Map<Fault, Long?>) {
        fun has(f: Fault): Boolean = faults.containsKey(f)

        /** The fault's value in ms, 0 when absent or given without one. */
        fun ms(f: Fault): Long = faults[f] ?: 0L
    }

    val NONE = Set(emptyMap())

    private const val PROPERTY = "debug.cv.fault"

    /** Test hook: replaces the property read. */
    @Volatile internal var readForTest: (() -> String?)? = null

    /** The faults set now. Read once per capture by its caller, never per chunk. Always [NONE] in a release build. */
    fun current(): Set {
        if (!BuildConfig.DEBUG) return NONE
        val raw = readForTest?.invoke() ?: readProperty()
        return parse(raw, debug = true)
    }

    /** Pure: [prop] is a comma list of `key` or `key=<ms>`; anything unknown or garbled is ignored. */
    fun parse(prop: String?, debug: Boolean): Set {
        if (!debug || prop.isNullOrBlank()) return NONE
        val found = HashMap<Fault, Long?>()
        for (part in prop.split(',')) {
            val kv = part.trim().split('=', limit = 2)
            val fault = Fault.entries.firstOrNull { it.key == kv[0].trim() } ?: continue
            if (kv.size == 2) {
                val v = kv[1].trim().toLongOrNull() ?: continue
                found[fault] = v.coerceAtLeast(0L)
            } else {
                found[fault] = null
            }
        }
        return Set(found)
    }

    private fun readProperty(): String? = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, PROPERTY) as? String
    }.getOrNull()
}
