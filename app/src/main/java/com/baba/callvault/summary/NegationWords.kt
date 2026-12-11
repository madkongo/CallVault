/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.summary

/**
 * The words that turn a statement into its opposite, grouped by language (G10 §6.3, N2-052): "We will sign" and "We will not
 * sign" are never one point. [SummaryDedupe] never merges two items whose difference is one of these.
 *
 * Matched against [SummaryDedupe]'s tokens: lowercased, split on everything that is not a letter or a digit, so "don't" is
 * "don" + "t" and both halves are listed. Chinese is not split on spaces, so its negators are matched INSIDE a token
 * ([INSIDE_TOKEN]). Hebrew negators also come with a one- or two-letter prefix ("ולא", "שלא", "כשאין").
 *
 * A missed negator only means a near-repeat survives (untidy); a word listed wrongly only means a near-repeat survives
 * too. Neither drops a point, which is the error that matters.
 */
object NegationWords {

    private val BY_LANGUAGE: Map<String, Set<String>> = mapOf(
        "en" to setOf(
            "not", "no", "never", "none", "nobody", "nothing", "neither", "nor", "cannot", "without",
            // The halves of n't contractions as the tokenizer splits them.
            "t", "don", "doesn", "didn", "won", "isn", "aren", "wasn", "weren", "shouldn", "wouldn", "couldn", "haven", "hasn", "hadn",
        ),
        "he" to setOf("לא", "אל", "אין", "אינו", "אינה", "אינם", "אינן", "איני", "בלי", "ללא", "מעולם", "שום", "אף"),
        "es" to setOf("no", "nunca", "jamás", "jamas", "ni", "ningún", "ningun", "ninguno", "ninguna", "nada", "nadie", "tampoco", "sin"),
        "fr" to setOf("ne", "n", "pas", "jamais", "aucun", "aucune", "rien", "sans", "ni", "nul", "nulle"),
        "de" to setOf("nicht", "kein", "keine", "keinen", "keinem", "keiner", "keines", "nie", "niemals", "nichts", "niemand", "ohne", "weder"),
        "pt" to setOf("não", "nao", "nunca", "nem", "nenhum", "nenhuma", "nada", "ninguém", "ninguem", "sem", "jamais"),
        "it" to setOf("non", "mai", "nessuno", "nessuna", "niente", "nulla", "né", "senza"),
        "ru" to setOf("не", "нет", "ни", "никогда", "ничего", "никто", "нельзя", "без"),
        "ar" to setOf("لا", "لم", "لن", "ليس", "ليست", "ما", "غير", "بدون", "بلا"),
        "pl" to setOf("nie", "nigdy", "żaden", "żadna", "żadne", "nic", "nikt", "bez"),
        "hu" to setOf("nem", "ne", "soha", "semmi", "senki", "sem", "nélkül", "nincs", "nincsenek"),
        "vi" to setOf("không", "chưa", "chẳng", "chả", "đừng", "chớ"),
        "zh" to emptySet(),
    )

    /** The languages covered, for the pinning test. */
    val languages: Set<String> get() = BY_LANGUAGE.keys

    /** Chinese negators, matched inside a token (no spaces to split on). */
    private val INSIDE_TOKEN = listOf('不', '没', '沒', '无', '無', '别', '別', '未', '非', '莫')

    private val WORDS: Set<String> = BY_LANGUAGE.values.flatten().toSet()

    /** The letters a Hebrew word can carry in front of it (and, that, when, to, in, the, from). */
    private const val HEBREW_PREFIXES = "ושכלבהמ"

    /** Whether [token] (already lowercased) is, or carries, a negation. */
    fun isNegation(token: String): Boolean {
        if (token in WORDS) return true
        if (token.any { it in INSIDE_TOKEN }) return true
        // Up to two Hebrew prefix letters ("ולא", "כשאין"), only when what is left is a negator.
        var rest = token
        repeat(2) {
            if (rest.length > 1 && rest[0] in HEBREW_PREFIXES) {
                rest = rest.substring(1)
                if (rest in WORDS) return true
            }
        }
        return false
    }
}
