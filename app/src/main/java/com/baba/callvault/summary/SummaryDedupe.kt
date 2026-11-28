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
     * How much of the longer item a pure addition must keep before it is the same point (§6.3): the shorter item is at
     * least this share of the longer one.
     */
    private const val SAME_POINT_RATIO = 0.8

    /**
     * Below this many words, only an exact match counts.
     *
     * Short items share words trivially: "Pay now" and "Pay later" are half identical by words and
     * mean opposite things.
     */
    private const val MINIMUM_WORDS_FOR_FUZZY = 4

    /** Two tokens this close (edits) are one word spelled twice: the measured mis-transcription ("הסכום" / "הסום"). */
    private const val MAX_SPELLING_EDITS = 2

    /** A token that is a prefix of another at least this long is the same word cut short. */
    private const val MIN_PREFIX_CHARS = 4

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
     * The comparable words of an item: no timestamp, no punctuation, no case.
     *
     * The stamp is stripped because two items differing only by their marker are the same point
     * cited twice, not two points.
     */
    private fun wordsOf(item: String): List<String> {
        val withoutStamp = TranscriptTimestamp.parseLeading(item)?.text ?: item
        return withoutStamp
            .lowercase()
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.isNotBlank() }
    }

    /**
     * Do these two items say the same thing? (G10 §6.3, N2-052.) Never when what differs carries a number, a date or a
     * "not": "send it by Monday" / "by Friday", "we will sign" / "we will not sign" and "pay 500" / "pay 300" are each
     * two points.
     *
     * | Difference between the word lists | Same point? |
     * |---|---|
     * | identical | yes |
     * | either has < 4 words and they differ | no |
     * | one substitution; neither token has a digit or is a negation; the two are spelled alike | yes |
     * | pure addition (shorter ⊆ longer, in order); the added tokens have no digit and no negation; shorter ≥ 80% of longer | yes |
     * | anything else | no |
     */
    private fun isSamePoint(a: List<String>, b: List<String>): Boolean {
        if (a == b) return true
        // Short items are compared strictly — see MINIMUM_WORDS_FOR_FUZZY.
        if (a.size < MINIMUM_WORDS_FOR_FUZZY || b.size < MINIMUM_WORDS_FOR_FUZZY) return false
        if (a.size == b.size) {
            val differing = a.indices.filter { a[it] != b[it] }
            if (differing.size != 1) return false
            val x = a[differing.single()]
            val y = b[differing.single()]
            return !isMeaningful(x) && !isMeaningful(y) && spelledAlike(x, y)
        }
        val (shorter, longer) = if (a.size < b.size) a to b else b to a
        val added = addedTokens(shorter, longer) ?: return false
        if (added.any(::isMeaningful)) return false
        return shorter.size >= SAME_POINT_RATIO * longer.size
    }

    /** A token whose change changes the claim: a number or a date (any digit), or a negation. */
    private fun isMeaningful(token: String): Boolean = token.any(Char::isDigit) || NegationWords.isNegation(token)

    /** The tokens [longer] adds to [shorter], when [shorter] is [longer] with only additions (in order); else null. */
    private fun addedTokens(shorter: List<String>, longer: List<String>): List<String>? {
        val added = mutableListOf<String>()
        var i = 0
        for (token in longer) {
            if (i < shorter.size && shorter[i] == token) i++ else added += token
        }
        return if (i == shorter.size) added else null
    }

    private fun spelledAlike(x: String, y: String): Boolean {
        val (short, long) = if (x.length <= y.length) x to y else y to x
        if (short.length >= MIN_PREFIX_CHARS && long.startsWith(short)) return true
        return editDistance(x, y) <= MAX_SPELLING_EDITS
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
