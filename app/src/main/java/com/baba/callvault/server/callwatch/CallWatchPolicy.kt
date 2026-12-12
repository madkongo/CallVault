/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

/**
 * The armed policy (design §5.6), versioned. Built by the app at every arm and on every write of a setting it reads; the recorder keeps it in
 * memory only, never in the dump, the log or a report.
 *
 * The recorder judges only what needs no number: recording off and phone calls off disarm; a direction whose automatic recording is off is
 * the Ask case (recorded, flagged `ask`, held until the user decides). Every rule that goes by the number (contacts lists, anonymous,
 * cross-country) is judged by the app with the call log BEFORE anything is published (D1), so a call recorded under such a rule is flagged
 * `rules_pending` and held until judged.
 */
data class CallWatchPolicy(
    val recordingOn: Boolean,
    val autoIncoming: Boolean,
    val autoOutgoing: Boolean,
    val fromAnswer: Boolean,
    val numberRuleIncoming: Boolean,
    val numberRuleOutgoing: Boolean,
    val source: String,
    val codec: String,
    val bitRate: Int,
    val stereo: Boolean,
) {
    fun encode(): String = listOf(
        "v=$VERSION", "on=${b(recordingOn)}", "in=${b(autoIncoming)}", "out=${b(autoOutgoing)}", "answer=${b(fromAnswer)}",
        "rule_in=${b(numberRuleIncoming)}", "rule_out=${b(numberRuleOutgoing)}", "source=$source", "codec=$codec", "rate=$bitRate", "stereo=${b(stereo)}",
    ).joinToString(";")

    companion object {
        const val VERSION = 1
        private fun b(v: Boolean) = if (v) "1" else "0"

        /** Null for anything this recorder cannot read in full (another version, a missing or malformed field): an unread policy never arms. */
        fun parse(text: String?): CallWatchPolicy? {
            if (text.isNullOrBlank() || text.length > MAX_LEN) return null
            // Strict: every part is one known key=value, so a value can never smuggle in another field.
            if (text.split(';').any { part -> part.indexOf('=') <= 0 || part.substringBefore('=') !in KEYS }) return null
            val f = text.split(';').mapNotNull { part -> part.indexOf('=').takeIf { it > 0 }?.let { part.substring(0, it) to part.substring(it + 1) } }.toMap()
            if (f["v"] != VERSION.toString()) return null
            fun flag(k: String): Boolean? = when (f[k]) { "1" -> true; "0" -> false; else -> null }
            val source = f["source"]?.takeIf { WORD.matches(it) } ?: return null
            val codec = f["codec"]?.takeIf { WORD.matches(it) } ?: return null
            val rate = f["rate"]?.toIntOrNull()?.takeIf { it in 1..2_000_000 } ?: return null
            return CallWatchPolicy(
                recordingOn = flag("on") ?: return null, autoIncoming = flag("in") ?: return null, autoOutgoing = flag("out") ?: return null,
                fromAnswer = flag("answer") ?: return null, numberRuleIncoming = flag("rule_in") ?: return null,
                numberRuleOutgoing = flag("rule_out") ?: return null, source = source, codec = codec, bitRate = rate, stereo = flag("stereo") ?: return null,
            )
        }

        private const val MAX_LEN = 512
        private val KEYS = setOf("v", "on", "in", "out", "answer", "rule_in", "rule_out", "source", "codec", "rate", "stereo")
        private val WORD = Regex("[a-z0-9_-]{1,32}")
    }
}
