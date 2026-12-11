/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import java.util.Locale

/**
 * Reads a cloud refusal (G10 §5.2, #372, H8, M10): did the service refuse the recording's container, or something else?
 *
 * A bare 400 is NOT a format refusal: an "audio too long" or a bad language parameter is a 400 too, and treating it as
 * one sent every recording on that service as WAV (11x the data) for a week. Only a positive reading says FORMAT:
 * a 415, or a 400 whose body names the format and nothing else. Anything ambiguous is [Reading.NONE], which the upload
 * settles with two more positive readings (container pass 1, then one WAV pass 1).
 *
 * The body is matched case-insensitively, as plain text (a JSON body is matched as its raw text), on whole words: a token
 * must not touch a letter or digit on either side ("ogg" is not in "logged"), except for a plural "s" after it. It is only matched
 * here: never logged, stored or shown. The token in the [Verdict] is a word from our own table, not from the body.
 */
object FormatRefusal {

    enum class Reading { FORMAT, OTHER, NONE }

    /** What the refusal said; [token] is our own key for the log (`file_format`, `model`, `codec+size`), or null. */
    data class Verdict(val reading: Reading, val token: String?)

    val NONE = Verdict(Reading.NONE, null)

    private const val HTTP_BAD_REQUEST = 400
    private const val HTTP_UNSUPPORTED_MEDIA = 415

    private val FORMAT_TOKENS = listOf(
        "file format", "audio format", "unsupported file", "invalid file", "could not decode", "codec", "mime",
        "content type", "content-type", "container", "ogg", "m4a", "opus",
    )

    /** A language, model, length or size complaint: WAV would be refused the same way. */
    private val OTHER_TOKENS = listOf("language", "model", "too long", "duration", "size")

    fun classify(status: Int, body: String): Verdict {
        if (status == HTTP_UNSUPPORTED_MEDIA) return Verdict(Reading.FORMAT, "status_415")
        if (status != HTTP_BAD_REQUEST) return NONE
        val text = body.lowercase(Locale.ROOT)
        val format = FORMAT_TOKENS.firstOrNull { containsWord(text, it) }?.let(::keyOf)
        val other = OTHER_TOKENS.firstOrNull { containsWord(text, it) }?.let(::keyOf)
        return when {
            format != null && other == null -> Verdict(Reading.FORMAT, format)
            format == null && other != null -> Verdict(Reading.OTHER, other)
            // M10: a format word AND a language/model/length/size word cannot be told apart; never a mark.
            format != null && other != null -> Verdict(Reading.NONE, "$format+$other")
            else -> NONE
        }
    }

    /** [token] in [text] as a whole word (a plural "s" allowed); linear, no regex. */
    private fun containsWord(text: String, token: String): Boolean {
        var from = 0
        while (true) {
            val at = text.indexOf(token, from)
            if (at < 0) return false
            var end = at + token.length
            if (end < text.length && text[end] == 's') end++
            val before = at == 0 || !text[at - 1].isLetterOrDigit()
            val after = end >= text.length || !text[end].isLetterOrDigit()
            if (before && after) return true
            from = at + 1
        }
    }

    private fun keyOf(token: String): String = token.replace(' ', '_').replace('-', '_')
}
