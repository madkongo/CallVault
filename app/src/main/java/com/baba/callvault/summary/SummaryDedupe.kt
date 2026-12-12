/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.summary

import com.baba.callvault.ui.common.TranscriptTimestamp

/**
 * Removing the same point said twice.
 *
 * Observed on the first real Hebrew summary this app produced: "Decisions" held four items, three of
 * them the same sentence, and "Key points" repeated one line three times. The model pads towards its
 * token budget — and raising that budget, which is what stopped whole runs being lost to truncation,
 * gave it more room to do exactly that.
 *
 * The prompt now asks it not to repeat itself. Small models ignore instructions about counts and
 * repetition, so this is the part that does not ask. Same reasoning as [SummaryCitations].
 *
 * **Near-identical, not identical.** The observed repeats were not byte-equal — one differed by a
 * single mis-transcribed word — so exact matching would have removed none of them.
 */
object SummaryDedupe {

    /**
     * Below this many words, only an exact match counts.
     *
     * Short items share words trivially: "Pay now" and "Pay later" are half identical by words and
     * mean opposite things.
     */
    private const val MINIMUM_WORDS_FOR_FUZZY = 4

    /** A typo is forgiven only inside a word at least this long: shorter words one edit apart are other words (hire/fire). */
    private const val MIN_TYPO_WORD_CHARS = 6

    /** Exactly one edit (insert, delete or substitute one letter): the measured mis-transcription is one letter. */
    private const val MAX_TYPO_EDITS = 1

    /** The summary with repeated points removed, keeping the first wording of each. */
    fun apply(summary: CallSummary): CallSummary {
        // One pass down the card, each list dropping what the ones above it already said.
        //
        // The order is by how specific a claim is, and it runs one way only: a decision is never
        // dropped for restating a key point. Observed on a real call — "Worth keeping" repeated
        // four of the six "Key points" word for word, which reads as the app padding the card.
        val decisions = withoutRepeats(summary.decisions)
        val actionItems = withoutRepeats(summary.actionItems, alreadySaid = decisions)
        val keyPoints = withoutRepeats(summary.keyPoints, alreadySaid = decisions + actionItems)
        val keyFacts = withoutRepeats(summary.keyFacts, alreadySaid = decisions + actionItems + keyPoints)

        return summary.copy(
            keyPoints = keyPoints,
            decisions = decisions,
            actionItems = actionItems,
            keyFacts = keyFacts
        )
    }

    /** [items] with anything that repeats an earlier item — or anything in [alreadySaid] — dropped. */
    private fun withoutRepeats(items: List<String>, alreadySaid: List<String> = emptyList()): List<String> {
        val seen = alreadySaid.map(::wordsOf).toMutableList()
        val kept = mutableListOf<String>()

        items.forEach { item ->
            val words = wordsOf(item)
            if (words.isEmpty() || seen.none { isSamePoint(words, it) }) {
                seen += words
                kept += item
            }
        }
        return kept
    }

    /**
     * The comparable words of an item: no timestamp, no punctuation, as written (case is compared ignoring it, but a
     * capital is kept so a name can be told from a word).
     *
     * The stamp is stripped because two items differing only by their marker are the same point
     * cited twice, not two points.
     */
    private fun wordsOf(item: String): List<String> {
        val withoutStamp = TranscriptTimestamp.parseLeading(item)?.text ?: item
        return withoutStamp
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.isNotBlank() }
    }

    /**
     * Do these two items say the same thing? Conservative on purpose (G10 §6.3, N2-052, review round 1): a summary that
     * repeats itself is untidy, one that drops a different point is wrong, and nobody can see what was dropped.
     *
     * | Difference between the word lists (case ignored) | Same point? |
     * |---|---|
     * | identical | yes |
     * | either has < 4 words and they differ | no |
     * | the same words but ONE, and that one is a single edit inside a word of >= 6 letters (a one-letter typo) | yes, unless the differing word is a negation, a date or number word, a digit, a pronoun, or capitalised (a name) |
     * | anything else (another word, an added word, two differences) | no |
     */
    private fun isSamePoint(a: List<String>, b: List<String>): Boolean {
        if (a.size != b.size) return false
        val differing = a.indices.filter { !a[it].equals(b[it], ignoreCase = true) }
        if (differing.isEmpty()) return true
        // Short items are compared strictly — see MINIMUM_WORDS_FOR_FUZZY.
        if (a.size < MINIMUM_WORDS_FOR_FUZZY || differing.size != 1) return false
        val x = a[differing.single()]
        val y = b[differing.single()]
        if (isMeaningful(x) || isMeaningful(y)) return false
        if (minOf(x.length, y.length) < MIN_TYPO_WORD_CHARS) return false
        return editDistance(x.lowercase(), y.lowercase()) <= MAX_TYPO_EDITS
    }

    /**
     * A word whose change changes the claim: a digit, a negation, a date or number word, a pronoun, or a capitalised
     * Latin word (likely a name: Dan / Ben).
     */
    private fun isMeaningful(token: String): Boolean {
        val lower = token.lowercase()
        return token.any(Char::isDigit) ||
            NegationWords.isNegation(lower) ||
            DateNumberWords.isDateOrNumber(lower) ||
            DateNumberWords.isPronoun(lower) ||
            isCapitalisedLatin(token)
    }

    private fun isCapitalisedLatin(token: String): Boolean {
        val first = token.first()
        return first.isUpperCase() && Character.UnicodeScript.of(first.code) == Character.UnicodeScript.LATIN
    }

    /** Levenshtein distance, two rows. Items are a sentence long, so this is a few hundred steps per pair. */
    private fun editDistance(x: String, y: String): Int {
        var previous = IntArray(y.length + 1) { it }
        var current = IntArray(y.length + 1)
        for (i in 1..x.length) {
            current[0] = i
            for (j in 1..y.length) {
                val cost = if (x[i - 1] == y[j - 1]) 0 else 1
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[y.length]
    }
}
