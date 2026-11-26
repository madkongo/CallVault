/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

/**
 * The pure half of the word search on the Transcripts and Summaries pages.
 *
 * Two jobs, both arithmetic on strings so they are tested without a database: what is typed
 * becomes an FTS MATCH expression, and a hit's text becomes the excerpt drawn under its row.
 */
object PageSearch {

    /** How many characters of context are shown either side of the match. */
    const val EXCERPT_RADIUS = 40

    /** An excerpt of a hit, and where in it the matched word sits ([matchStart] == [matchEnd] when it could not be found). */
    data class Excerpt(val text: String, val matchStart: Int, val matchEnd: Int)

    /**
     * [query] as a safe FTS MATCH expression: each word a quoted phrase, so what is typed is words
     * to find rather than operators, with embedded quotes doubled per SQLite's rule.
     *
     * With [prefixLast], the last word matches as a prefix — what someone still typing means by it.
     * Measured against sqlite's FTS4: a quoted prefix (`"בדי"*`) matches nothing, a bare one (`בדי*`)
     * does, so the last word goes unquoted — but only when it is letters and digits alone. Anything
     * else in it (a hyphen, a quote, a colon) is an operator once unquoted, and one such crash has
     * already been paid for.
     */
    fun matchExpression(query: String, prefixLast: Boolean): String {
        val words = query.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        return words.mapIndexed { index, word -> term(word, prefixLast && index == words.lastIndex) }.joinToString(" ")
    }

    /**
     * Every plain MATCH expression that finds [query]. A word made only of digits is searched in ASCII digits first, then in
     * Arabic-Indic and Persian digits (a transcript may hold any of them, N2-138), and in the script it was typed in if that is
     * none of those. Other words are as typed. When the combinations would pass [MAX_FORMS], each digit word is cut to ASCII plus
     * the script the user typed, and as a last step to the typed script alone: the typed script is never the one dropped.
     *
     * Each one is a plain AND of quoted words, with no `OR` and no parentheses: whether the phone's SQLite was built with the
     * enhanced query syntax is not something to depend on. The caller runs each as its own MATCH and merges the rows
     * ([TranscriptRepository.mergeForms]). Blank input gives an empty list. The number of expressions is capped at [MAX_FORMS].
     */
    fun matchExpressions(query: String, prefixLast: Boolean): List<String> {
        val words = query.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return emptyList()
        var forms = words.map { digitForms(it) }
        // A query of many digit words would multiply out: ASCII plus what was typed, then what was typed only, until it fits.
        if (forms.fold(1) { n, f -> n * f.size } > MAX_FORMS) forms = words.map { listOf(asciiOf(it), it).distinct() }
        if (forms.fold(1) { n, f -> n * f.size } > MAX_FORMS) forms = words.map { listOf(it) }
        return forms.fold(listOf(emptyList<String>())) { acc, wordForms ->
            acc.flatMap { prefix -> wordForms.map { prefix + it } }
        }.map { combo ->
            combo.mapIndexed { index, word -> term(word, prefixLast && index == combo.lastIndex) }.joinToString(" ")
        }
    }

    /** The most MATCH queries one search runs. */
    const val MAX_FORMS = 16

    private fun term(word: String, asPrefix: Boolean): String =
        if (asPrefix && word.all { it.isLetterOrDigit() }) "$word*"
        else "\"${word.replace("\"", "\"\"")}\""

    private fun asciiOf(word: String): String =
        if (word.all { Character.digit(it, 10) >= 0 }) com.baba.callvault.utils.PhoneNumberManager.asciiDigits(word) else word

    /**
     * The forms a word is searched in: for a word made only of digits, ASCII first, then Arabic-Indic, then Persian, then the typed
     * form when it is in none of those (Bengali digits, say); any other word as typed. Typed and stored forms need not agree.
     */
    private fun digitForms(word: String): List<String> {
        if (!word.all { Character.digit(it, 10) >= 0 }) return listOf(word)
        val ascii = asciiOf(word)
        fun shifted(zero: Char) = ascii.map { zero + (it - '0') }.joinToString("")
        return linkedSetOf(ascii, shifted('\u0660'), shifted('\u06F0'), word).toList()
    }

    /**
     * [text] cut to [radius] characters either side of the first typed word found in it, with an
     * ellipsis on each side that was cut. When none of the words can be found — FTS folds case and
     * diacritics that a plain comparison does not — the row still matched, so the excerpt is the
     * start of the text with nothing marked, rather than no excerpt. Blank text gives null.
     */
    fun excerpt(text: String, query: String, radius: Int = EXCERPT_RADIUS): Excerpt? {
        val body = text.trim().replace(Regex("\\s+"), " ")
        if (body.isEmpty()) return null

        val words = query.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        val found = words
            .flatMap { digitForms(it) }
            .map { word -> word to body.indexOf(word, ignoreCase = true) }
            .filter { (_, at) -> at >= 0 }
            .minByOrNull { (_, at) -> at }
        val (word, at) = found ?: ("" to 0)

        val from = (at - radius).coerceAtLeast(0)
        val to = (at + word.length + radius).coerceAtMost(body.length)
        val head = if (from > 0) "…" else ""
        val tail = if (to < body.length) "…" else ""
        val start = head.length + (at - from)
        return Excerpt(head + body.substring(from, to) + tail, start, start + word.length)
    }
}
