/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.summary

/**
 * Words whose change changes a summary item's claim even though they are spelled alike (review G10-D r1, N2-052): a day, a
 * month, a number written as a word, and who did it. [SummaryDedupe] never merges two items that differ by one of these
 * ("Tuesday" / "Thursday", "June" / "July", "two" / "ten", "him" / "her", "שישי" / "שלישי", "הוא" / "היא").
 *
 * English and Hebrew, the app's main languages. Matched against lowercased tokens; a Hebrew word may carry up to two prefix
 * letters ("ביום", "וביום"). Listing a word too many only keeps a near-repeat (untidy); missing one could drop a point.
 */
object DateNumberWords {

    private val EN_DATES = setOf(
        "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday",
        "mon", "tue", "tues", "wed", "thu", "thur", "thurs", "fri", "sat", "sun",
        "january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december",
        "jan", "feb", "mar", "apr", "jun", "jul", "aug", "sep", "sept", "oct", "nov", "dec",
        "today", "tomorrow", "yesterday", "tonight", "morning", "evening", "noon", "midnight", "week", "month", "year",
    )

    private val EN_NUMBERS = setOf(
        "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
        "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen",
        "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety", "hundred", "thousand", "million", "billion",
        "first", "second", "third", "fourth", "fifth", "sixth", "seventh", "eighth", "ninth", "tenth",
        "half", "quarter", "double", "twice", "once", "dozen",
    )

    private val HE_DATES = setOf(
        "ראשון", "שני", "שלישי", "רביעי", "חמישי", "שישי", "שבת",
        "ינואר", "פברואר", "מרץ", "מרס", "אפריל", "מאי", "יוני", "יולי", "אוגוסט", "ספטמבר", "אוקטובר", "נובמבר", "דצמבר",
        "היום", "מחר", "אתמול", "מחרתיים", "הערב", "בוקר", "ערב", "צהריים", "לילה", "שבוע", "חודש", "שנה",
    )

    private val HE_NUMBERS = setOf(
        "אפס", "אחד", "אחת", "שניים", "שתיים", "שתי", "שני", "שלוש", "שלושה", "ארבע", "ארבעה", "חמש", "חמישה",
        "שש", "שישה", "שבע", "שבעה", "שמונה", "תשע", "תשעה", "עשר", "עשרה", "עשרים", "שלושים", "ארבעים", "חמישים",
        "שישים", "שבעים", "שמונים", "תשעים", "מאה", "מאתיים", "מאות", "אלף", "אלפיים", "אלפים", "מיליון", "חצי", "רבע",
    )

    private val EN_PRONOUNS = setOf(
        "i", "me", "my", "mine", "you", "your", "yours", "he", "him", "his", "she", "her", "hers", "we", "us", "our", "ours",
        "they", "them", "their", "theirs", "it", "its",
    )

    private val HE_PRONOUNS = setOf(
        "אני", "אתה", "את", "הוא", "היא", "אנחנו", "אנו", "אתם", "אתן", "הם", "הן",
        "אותו", "אותה", "אותי", "אותך", "אותם", "אותן", "אותנו", "לו", "לה", "לי", "לך", "להם", "להן", "לנו",
        "שלו", "שלה", "שלי", "שלך", "שלהם", "שלהן", "שלנו",
    )

    private val DATES_AND_NUMBERS = EN_DATES + EN_NUMBERS + HE_DATES + HE_NUMBERS
    private val PRONOUNS = EN_PRONOUNS + HE_PRONOUNS

    /** The letters a Hebrew word can carry in front of it (and, that, when, to, in, the, from). */
    private const val HEBREW_PREFIXES = "ושכלבהמ"

    fun isDateOrNumber(token: String): Boolean = matches(token, DATES_AND_NUMBERS)

    fun isPronoun(token: String): Boolean = matches(token, PRONOUNS)

    private fun matches(token: String, words: Set<String>): Boolean {
        if (token in words) return true
        var rest = token
        repeat(2) {
            if (rest.length > 1 && rest[0] in HEBREW_PREFIXES) {
                rest = rest.substring(1)
                if (rest in words) return true
            }
        }
        return false
    }
}
