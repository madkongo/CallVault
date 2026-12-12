/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import java.security.MessageDigest

/**
 * The rules that make a log line safe to paste into a public GitHub issue.
 *
 * Pure logic, no Android and no state, so it can be unit tested directly — [AppLogger] only supplies
 * the per-install salt and calls [redact] on every write.
 *
 * Two kinds of personal data reach the log:
 *
 * 1. **Phone numbers**, which are simply removed. They are worthless for reading a log anyway.
 * 2. **Contact names**, which arrive constantly and were not redacted at all until now, because a
 *    recording's `displayName` *is* its filename and the filename carries the contact:
 *    `20260825_130207.420+0300_out_Some Person.ogg`. Dozens of log sites interpolate that name
 *    ("Transcribed $displayName", "Could not draw $displayName", …), so redacting at the call sites
 *    was never going to hold — the next person to log a display name would reintroduce the leak.
 *    They are **pseudonymised** rather than removed: the name becomes a short stable token, so the
 *    same contact reads as the same token on every line, in every recording, and across separate
 *    reports from the same user — which is exactly the correlation a bug report needs — while the
 *    name itself never leaves the device.
 */
object LogRedaction {

    /** What a phone number becomes. Unchanged from the original rule, so old logs still read alike. */
    private const val PHONE_PLACEHOLDER = "[PHONE_REDACTED]"

    /**
     * What a contact name becomes when there is no salt (G12-B0: the always-on target, and the recorder process, have
     * none). Removed rather than pseudonymised; a token is never made from a guessable salt.
     */
    const val NAME_PLACEHOLDER = "[name]"

    /**
     * How many hex digits of the salted digest a contact token carries.
     *
     * Four (16 bits) is a deliberate readability/collision trade. Two distinct contacts collide with
     * probability n(n-1)/2/65536 over the n distinct people in one log window: ~1.5% at 40 people,
     * ~7% at 100. A collision costs a moment's confusion when reading, never a leak, and the log
     * window is a few days of calls rather than a whole contact list. Widen this constant if that
     * ever bites; nothing else needs to change, and only token *width* changes with it.
     */
    internal const val TOKEN_HEX_DIGITS = 4

    /**
     * Longest run accepted as the contact field of a filename: the file-name limit, since a typed-in
     * template adds its own text to the contact's. Caps regex backtracking.
     */
    private const val MAX_NAME_RUN = 255

    /**
     * The original, unchanged phone-number rule.
     *
     * Note it is *not* applied to the timestamp of a recording filename — see [redact]. On its own it
     * happily eats one: `20260825_130207.420+0300` used to come out as
     * `[PHONE_REDACTED]_[PHONE_REDACTED]+0300`, which is why two log lines about two different calls
     * were previously indistinguishable except by the contact name they leaked.
     */
    /**
     * Units we log numbers in. A number followed by one of these is a measurement, not a person.
     *
     * Needed because the rule below cannot tell `4685000 frames` from an Israeli mobile written bare
     * as `0544557278` — both are unbroken digit runs of the same length, and no pattern separates
     * them. What *does* separate them is the word we ourselves put next to it.
     *
     * Found by reading a real log rather than by reasoning: `HandoffEncoder finished:
     * [PHONE_REDACTED] frames` had been shipping for months. That line exists for no purpose other
     * than reporting how much audio was captured, and the number was the entire content of it.
     *
     * Only 7-digit-and-longer runs ever reached the rule, which is why `48000 Hz` and `(97627 ms)`
     * were never affected and the damage stayed invisible. Keep this list to units *we* emit; it is
     * an exception to a privacy rule, so a loose entry here is a leak rather than an inconvenience.
     */
    private const val MEASUREMENT_UNITS = "frames|samples|bytes|ms|Hz|kHz|KB|MB|GB"

    /**
     * Keys we log a measurement under (`initialDelayMs=3600000`, `size=1234567`, `pid: 4242`): a number right after
     * one is not a person (review N12). Matched as the END of the key so camelCase and snake_case keys count; the
     * key must start at a word or camelCase boundary (`initialDelayMs`, `frame_count`), so `account=`, `phoneAccount=` and `discount=` are still redacted.
     * Deliberately short: `number`, `phone`, `from`, `to`, `id` are not here, and an unknown key still redacts.
     *
     * Only ever used INSIDE a look-behind, so it consumes the boundary itself: the start of the text or a character that
     * is not a letter or digit (`_` included) before a lower-case key, a lower-case letter or digit before a camelCase one.
     * No nested look-around and no `*` or `+`: Android's ICU engine needs a look-behind with a bounded maximum length and
     * threw at class load on the nested form (2026-11-26, a startup crash on the OP9). RegexLookBehindIcuGuardTest holds it.
     */
    private const val MEASUREMENT_KEYS =
        "(?:(?:^|[^A-Za-z0-9])(?i:ms|millis|bytes|size|elapsed|pid|uid|version|length|duration|delay|timeout|count|frames|samples)" +
            "|[a-z0-9](?:Ms|Millis|Bytes|Size|Elapsed|Pid|Uid|Version|Length|Duration|Delay|Timeout|Count|Frames|Samples))"

    /**
     * Keys whose value is a plain whole number we log (`uptime=1234567890`, `ppid=4242`, `tail0=…`, `gap0=…`). The exemption is
     * narrower than for [MEASUREMENT_KEYS]: only a value with no leading 0 and no separator inside, so `ppid=0541234567` and
     * `uptime=541-234-5678` are still hidden as numbers. Consumes its boundary, like [MEASUREMENT_KEYS].
     */
    private const val WHOLE_NUMBER_KEYS =
        "(?:(?:^|[^A-Za-z0-9])(?i:ppid|uptime|tail0|gap0)|[a-z0-9](?:Ppid|Uptime))"

    /**
     * `pid 4242` and `(pid 4242)`: a process id after the word `pid` and a space, the form several templates print (the `pid=` and
     * `pid:` forms are in [MEASUREMENT_KEYS]). Same narrow rule as [WHOLE_NUMBER_KEYS]: only a whole number with no leading 0 and no
     * separator inside is exempt, so `pid 0541234567` is still hidden. A 7-digit pid is long enough to match the phone rule otherwise.
     */
    private const val PID_WORD_KEY = "(?:^|[^A-Za-z0-9])(?i:pid) "

    /** The value after a [WHOLE_NUMBER_KEYS] key that stays unhidden: starts with 1-9, then digits, and no separator-and-digit after. */
    private const val WHOLE_NUMBER_VALUE = "[1-9][0-9]*(?![-.\\s]?[0-9])"

    /** `…At=<epoch ms>` (`startedAt=1700000000000`): unhidden only when the value is exactly 13 digits. */
    private const val EPOCH_MS_KEY = "[a-z0-9]At"
    private const val EPOCH_MS_VALUE = "[0-9]{13}(?![0-9])"

    /*
     * "Not (after KEY and followed by VALUE)" below is written as two zero-width tests at the same place: not after the key,
     * or not followed by the value, `(?>(?<!KEY)|(?!VALUE))`. ICU rejects the one-piece form `(?<!KEY(?=VALUE))`: it counts
     * the look-ahead's `*` into the look-behind's length. Atomic, so a failed match does not try the second test again after
     * the first passed; both consume nothing, so the result is the same. Kept as literals so RegexLookBehindIcuGuardTest
     * reads the whole rule.
     */
    private val PHONE_REGEX = Regex(
        "(?<!\\d)" +                      // Negative Lookbehind: Don't start in the middle of another number
            "(?<!$MEASUREMENT_KEYS[=:]\\s?)" + // ...nor right after a measurement key
            "(?>(?<!$WHOLE_NUMBER_KEYS[=:]\\s?)|(?!$WHOLE_NUMBER_VALUE))" + // ...nor a whole number after uptime, ppid, tail0, gap0
            "(?>(?<!$PID_WORD_KEY)|(?!$WHOLE_NUMBER_VALUE))" +               // ...nor a whole number after the word pid and one space
            "(?>(?<!$EPOCH_MS_KEY[=:]\\s?)|(?!$EPOCH_MS_VALUE))" +           // ...nor an epoch-ms value after an ...At key
            // G12-B0 (security H2, R2-3): up to three separators from [-.\s/_] between groups ("054 - 455 7278",
            // "054/455/7278", "054_4557278"), and an optional (0) trunk after a country code ("+972 (0)54 …"). Bounded,
            // and disjoint from the digit classes on both sides, so still linear (RegexCostGuardTest). `,` and `·` are
            // not separators, so a pid or uid list ("pids: 4242, 4300, 4301") is never joined into a number (R3-2).
            "(?:\\+?\\d{1,3}[-.\\s/_]{0,3}(?:\\(0\\)[-.\\s/_]{0,3})?)?" + // Optional Country Code (+1, 33, +972 (0))
            "(?:\\(\\d{1,4}\\)|\\d{1,4})" + // Area code (with or without parentheses)
            "[-.\\s/_]{0,3}\\d{3,4}" +          // Prefix
            "[-.\\s/_]{0,3}\\d{3,4}" +          // Line number
            "(?!\\d)" +                   // Negative Lookahead: Don't end in the middle of another number
            "(?!\\s*(?:$MEASUREMENT_UNITS)\\b)" + // ...and it is a measurement, not a number to hide
            "(?![sB]\\b)"                    // ...or carries a short unit stuck to it (4096000B, 1234567s)
    )

    /**
     * Every extension a name in the recordings folder may end in: our own two and every import format
     * (`ImportableAudio.ACCEPTED_EXTENSIONS`, which a test holds this list to). A missing one is a leak.
     * Declared before the patterns built from it: an object's fields initialise top to bottom.
     */
    internal val NAME_EXTENSIONS = listOf("ogg", "m4a", "opus", "oga", "mp4", "aac", "mp3", "wav")

    /** Sidecar files beside a recording (.md notes, .json details) carry the same name, so they are redacted too. */
    private val SIDECAR_EXTENSIONS = listOf("md", "json")

    /** Built once: the pre-filter below runs on every line, and a list per `.` was its largest cost (G12-B0 budget). */
    private val ALL_EXTENSIONS = NAME_EXTENSIONS + SIDECAR_EXTENSIONS

    private val EXTENSION_PATTERN = "\\.(?i:${(NAME_EXTENSIONS + SIDECAR_EXTENSIONS).joinToString("|")})"

    /**
     * A recording filename, split into the parts that identify a call and the one part that
     * identifies a *person*.
     *
     * The grammar is the one both `RecordingFileNameFormatter` and `VoipRecordingCoordinator` emit
     * and `RecordingsRepository.parseName` reads back:
     *
     *   `{date}[_in|_out|_voip[-App]|_import[_transcribeonly]][_{contact or number}].{ext}`
     *
     * with `{date}` = `yyyyMMdd_HHmmss.SSSZ` and `{ext}` any of [NAME_EXTENSIONS]: an import keeps its
     * own format and part of its source name ("…_import_Mom.mp3"). Since 2.5.0 the user may type the
     * template, so the joiner before the contact may also be spaces or hyphens ("{date} - {contact}").
     * Group 1 (the timestamp), group 2 (direction, the VoIP marker with its app, or the import marker),
     * group 3 (the joiner) and group 5 (the extension) name nobody and are kept verbatim — they are the
     * whole reason a redacted log is still readable. Only group 4 is replaced.
     *
     * The marker requires a joiner or `.` after it so a contact called "info desk" is not read as an
     * incoming call, and the contact run excludes path separators and newlines so a match can never
     * run off the end of a filename into the rest of the line.
     *
     * **Percent-encoding is accepted for the timestamp's UTC offset**, because the single most common
     * way a filename reaches the log is not as a filename at all — it is inside a SAF document URI:
     *
     *   `content://…/document/primary%3ARecordings%2F20260816_120000.000%2B0300_in_John%20Doe.ogg`
     *
     * Fifteen log sites print one of those (playback errors, delete failures, decode failures, …). The
     * name is right there with its spaces as `%20`; only the `+` of the offset is encoded differently,
     * so accepting `%2B` is the whole difference between covering those sites and not. The `%20`s in
     * the contact run need no special handling — they are just characters in the run.
     */
    private val RECORDING_NAME_REGEX = Regex(
        "(\\d{8}_\\d{6}\\.\\d{3}(?:[+-]|%2[BbDd])\\d{4}" +                // 1: {date}, raw or URI-encoded,
            "|(?<!\\d)${FileNameStamp.DAY_PATTERN}(?:[_ T-]|%20)${FileNameStamp.TIME_PATTERN}(?!\\d))" + // or {day}+{time} (#82)
            "((?:_(?:in|out|import(?:_transcribeonly)?|voip(?:-[^_\\s.]+)?)" +
            "(?=[_.\\s-]|%20))?)" +                                     // 2: direction / voip[-App] / import
            "(?:((?:[_\\s-]|%20)+)([^/\\\\\\n]{1,$MAX_NAME_RUN}?))?" +      // 3: joiner, 4: contact or number
            "($EXTENSION_PATTERN)"                                      // 5: file extension
    )

    /** A token this class has already produced. Matching it again must be a no-op — see [redact]. */
    private val CONTACT_TOKEN_REGEX = Regex("\\[C:[0-9a-f]{$TOKEN_HEX_DIGITS}]")

    /**
     * Cheap pre-filter for [RECORDING_NAME_REGEX] and [HONOR_NAME_REGEX].
     *
     * [redact] runs on **every** log write, so the name regexes have to earn their place. Both end in
     * [EXTENSION_PATTERN] — a literal `.` and one of [NAME_EXTENSIONS], any case — so a line holding no such
     * extension cannot hold a name either. Looking for the extension is a linear scan with no regex machinery.
     * (2.5.2 first passed any line with a `_` or a `.`, which is most lines.) The test is derived from the part
     * both regexes require, so it cannot hide a name they would have matched.
     */
    internal fun mayContainRecordingName(message: String): Boolean {
        var dot = message.indexOf('.')
        while (dot >= 0) {
            for (ext in ALL_EXTENSIONS) {
                if (message.regionMatches(dot + 1, ext, 0, ext.length, ignoreCase = true)) return true
            }
            dot = message.indexOf('.', dot + 1)
        }
        return false
    }

    /**
     * Redacts a single log line: phone numbers out, contact names pseudonymised.
     *
     * **Order matters, and it is not "one rule then the other".** The phone rule would eat the
     * timestamp of every filename it saw, and the name rule would then be pseudonymising
     * `[PHONE_REDACTED]`. So the line is walked once: the spans that are recording filenames are
     * rewritten by [safeRecordingName], and the phone rule is applied to everything *between* them.
     * Inside a filename the number case is still handled — a call with no contact carries the number
     * in the contact slot, and that slot is checked against the phone rule explicitly.
     *
     * Idempotent. It has to be: a daemon line is redacted in the daemon process and again in the app
     * at export time, and logcat lines collected for the report were already redacted when the app
     * wrote them. Re-tokenising an existing token would give the same contact two different tokens in
     * one report and destroy the correlation this exists to provide.
     *
     * @param salt this install's random salt, from `AppPreferences.getLogPseudonymSalt`; null where there is none (the
     *   always-on target, the recorder process), and then a name becomes [NAME_PLACEHOLDER].
     * @param namesAroundDate the user's file-name template puts text both before and after `{date}`
     *   ([namesAroundDate] of the template). Then nothing in the line tells "Mom Cohen {date} in.ogg"
     *   from "Transcribed {date}_in_….ogg", so any text in front of a date is hidden, prose included.
     */
    fun redact(message: String, salt: String?, namesAroundDate: Boolean = false): String =
        redactPeople(redactEmails(redactApiKeys(message)), salt, namesAroundDate)

    /**
     * E-mail addresses — the Google account above all, which a Drive or sign-in exception can quote, and which the
     * always-on crash journal and ANR traces carry into every report. Before the phone rule, so the digits of an
     * address are not read as a number. Needs a dot and a letter-only top-level part after the `@`, so
     * `java.lang.Object@1a2b3c4d` and the Honor `@{number}_{stamp}` names are not addresses. Idempotent.
     */
    fun redactEmails(message: String): String =
        if (!message.contains('@')) message else EMAIL_REGEX.replace(message, EMAIL_PLACEHOLDER)

    private const val EMAIL_PLACEHOLDER = "[EMAIL_REDACTED]"

    private val EMAIL_REGEX =
        Regex("""(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+@(?:[A-Za-z0-9-]+\.)+[A-Za-z]{2,}(?![A-Za-z0-9-])""")

    private val DATE_IN_TEMPLATE = Regex("""\{date\}|\{day-?\}[_ T-]\{time-?\}""")

    /**
     * True when [template] has text both before and after `{date}` ("{contact_name} {date} {direction}").
     * A template with nothing after the date needs no help: a name that ends at its date is caught anyway.
     */
    fun namesAroundDate(template: String): Boolean {
        // The date is `{date}`, or the `{day}` + `{time}` pair that stands for it (#82).
        val span = DATE_IN_TEMPLATE.find(template)?.range ?: return false
        return template.substring(0, span.first).isNotBlank() && template.substring(span.last + 1).isNotBlank()
    }

    /**
     * API keys for cloud transcription (issue #48), in case one ever reaches a line: Groq's `gsk_…`,
     * OpenRouter's and OpenAI's `sk-…`, and anything after `Bearer `. Nothing logs a key on purpose —
     * this is the net under that rule, so a mistake costs a placeholder rather than someone's account.
     *
     * First, so the phone rule never sees a key's digits. Idempotent: the placeholder matches nothing.
     */
    fun redactApiKeys(message: String): String =
        if (!message.contains("sk") && !message.contains("Bearer", ignoreCase = true)) message
        else API_KEY_REGEX.replace(message, KEY_PLACEHOLDER)

    private const val KEY_PLACEHOLDER = "[KEY_REDACTED]"

    private val API_KEY_REGEX = Regex(
        "(?i)(?:\\bbearer\\s+[A-Za-z0-9._~+/=-]{8,}|\\b(?:gsk_|sk-or-v1-|sk-proj-|sk-)[A-Za-z0-9_-]{12,})"
    )

    private fun redactPeople(message: String, salt: String?, namesAroundDate: Boolean): String {
        if (!mayContainRecordingName(message)) return redactNumbers(message)

        val out = StringBuilder(message.length + 16)
        var cursor = 0
        // The two shapes never overlap (their dates differ), but an earlier match always wins.
        val matches = (RECORDING_NAME_REGEX.findAll(message).map { it to false } +
            HONOR_NAME_REGEX.findAll(message).map { it to true })
            .sortedBy { (match, _) -> match.range.first }
        for ((match, isHonor) in matches) {
            if (match.range.first < cursor) continue
            if (isHonor) {
                val prefixStart = nameStart(message, match.range.first, cursor)
                out.append(redactNumbers(message.substring(cursor, prefixStart)))
                out.append(safeHonorName(message.substring(prefixStart, match.range.first), match, salt))
            } else {
                val prefix = personPrefix(message, match, cursor, namesAroundDate)
                val prefixStart = prefix?.first ?: match.range.first
                out.append(redactNumbers(message.substring(cursor, prefixStart)))
                if (prefix != null) {
                    // The joiner between the prefix and the date is kept; only the fields before it change.
                    out.append(safePersonPrefix(message.substring(prefix.first, prefix.last), salt))
                    out.append(message, prefix.last, match.range.first)
                }
                out.append(safeRecordingName(match, salt))
            }
            cursor = match.range.last + 1
        }
        out.append(redactNumbers(message.substring(cursor)))
        return out.toString()
    }

    /** The fewest digits the phone rule can match: a 1-digit area code, then 3 and 3. */
    private const val PHONE_MIN_DIGITS = 7

    /**
     * [PHONE_REGEX] over [text], skipped when [text] holds fewer than [PHONE_MIN_DIGITS] ASCII digits, which it then cannot
     * match (G12-B0 cost budget: the redactor runs on every write, and most lines hold few digits).
     */
    private fun redactNumbers(text: String): String {
        var digits = 0
        for (c in text) if (c in '0'..'9' && ++digits >= PHONE_MIN_DIGITS) return PHONE_REGEX.replace(text) { phoneOrValueList(text, it) }
        return text
    }

    /**
     * Security R5/S1 (G12-B0 r2-r3): a match is a phone number, except a slash list of values we log (audio buffer and
     * rate lists): every separator is `/`, it does not start with `0`, `+` or `(`, it has 3 or more groups, and the
     * groups double each time (each ratio 1.9-2.1: `480/960/1920`, `1024/2048/4096`) or are all equal
     * (`4800/4800/4800`). Anything else with a slash is a number: `415/555/1234`, `1/415/555/1234`, `415/555-1234`.
     * A random number passes the progression test about 0.3 % of the time (security review r2).
     */
    private fun phoneOrValueList(text: String, match: MatchResult): String =
        if (isValueList(match.value) || isDumpColumns(text, match)) match.value else PHONE_PLACEHOLDER

    /**
     * An audio dump's record row prints `SRate  Source Server`: `48000      1 00000000`. Source (1-2 digits) and Server (8 hex digits that
     * happen to be all digits), with the FrmCnt after them, are columns, not a number (BabApps #523). Only a match of exactly that shape, right after a sample rate and
     * at least two spaces of column padding, is kept; a number after a rate is still redacted.
     */
    private val DUMP_COLUMNS = Regex("""\d{1,2} \d{8}(?: {1,3}\d{1,5})?""")
    private val DUMP_RATES = listOf("8000", "11025", "16000", "22050", "24000", "32000", "44100", "48000", "96000")

    private fun isDumpColumns(text: String, match: MatchResult): Boolean {
        if (!DUMP_COLUMNS.matches(match.value)) return false
        var i = match.range.first
        var spaces = 0
        while (i > 0 && text[i - 1] == ' ') { i--; spaces++ }
        if (spaces < 2) return false
        return DUMP_RATES.any { r -> i >= r.length && text.regionMatches(i - r.length, r, 0, r.length) && (i == r.length || !text[i - r.length - 1].isDigit()) }
    }

    private const val MIN_LIST_GROUPS = 3
    private const val RATIO_LOW = 1.9
    private const val RATIO_HIGH = 2.1

    private fun isValueList(value: String): Boolean {
        if (!value.contains('/') || value[0] == '0' || value[0] == '+' || value[0] == '(') return false
        if (value.any { it != '/' && it !in '0'..'9' }) return false
        val groups = value.split('/').map { it.toLongOrNull() ?: return false }
        if (groups.size < MIN_LIST_GROUPS || groups.any { it == 0L }) return false
        if (groups.all { it == groups[0] }) return true
        return groups.zipWithNext().all { (a, b) -> b.toDouble() / a in RATIO_LOW..RATIO_HIGH }
    }

    /**
     * Rebuilds an Honor-preset name (#56): the contact becomes a token (or [PHONE_PLACEHOLDER] for an unsaved
     * caller, whose number stands in for the name), the number becomes [PHONE_PLACEHOLDER], and the `@` — plain
     * or `%40` — the time and the extension are kept.
     */
    private fun safeHonorName(name: String, match: MatchResult, salt: String?): String {
        val (at, number, stamp, extension) = match.destructured
        val decodedName = percentDecode(name).trim()
        val safeName = when {
            name.isEmpty() || isRedactedToken(name) -> name
            PHONE_REGEX.matches(decodedName) -> PHONE_PLACEHOLDER
            else -> personToken(name, salt)
        }
        val safeNumber = if (number.isEmpty()) "" else PHONE_PLACEHOLDER
        return safeName + at + safeNumber + "_" + stamp + extension
    }

    /**
     * The person fields of a contact-first filename, as (where they start, where the joiner before the date
     * starts), or null when there are none.
     *
     * The presets added in 2.4.5 (`{contact_name}_{phone_number}_{date}`, `{number}_{contact}_{date}`,
     * `{contact}_{date}`, `{number}_{date}`) put the person BEFORE the date and nothing after it, so
     * [RECORDING_NAME_REGEX] matches only the bare `{date}.ext` tail. A name typed in 2.5.0 may join them
     * with spaces or hyphens instead ("{contact} - {date}") and may carry more after the date.
     *
     * Text before the date counts as person fields when any of these holds:
     * - nothing follows the date but the extension (a date-first name always has a marker or a contact);
     * - the joiner holds a `_` or `-`, which our prose never puts in front of a date;
     * - the run is enclosed by a quote or a path separator, so it is part of the same filename;
     * - the user's template puts text on both sides of the date ([namesAroundDate]).
     * Otherwise a bare "Transcribed {date}_in_…" passes none of them and keeps its word.
     *
     * A name may hold spaces, so nothing inside the line says where it begins. We walk back to the
     * nearest character a log line puts around a name — a quote, a path or URI separator, `:` `=` `(`
     * — or to the start of the line. A bare `Transcribed John Doe_…` therefore takes "Transcribed"
     * with it: losing a word of our own prose is the price; printing a name is not an option.
     * Tokens this class already wrote (`[C:…]`, `[PHONE_REDACTED]`) are stepped over whole, so a
     * second pass finds the same span and leaves it alone.
     */
    private fun personPrefix(message: String, match: MatchResult, cursor: Int, namesAroundDate: Boolean): IntRange? {
        val dateStart = match.range.first
        val joinerStart = joinerStart(message, dateStart, cursor)
        if (joinerStart == dateStart) return null
        val start = nameStart(message, joinerStart, cursor)
        if (start >= joinerStart) return null

        val (_, marker, _, who, _) = match.destructured
        val dateLast = marker.isEmpty() && who.isEmpty()
        val tiedToTheDate = message.substring(joinerStart, dateStart).any { it == '_' || it == '-' }
        val enclosed = start > 0 && (message[start - 1] in FILENAME_OPENERS || endsWithEncodedSeparator(message, start))
        return if (namesAroundDate || dateLast || tiedToTheDate || enclosed) start..joinerStart else null
    }

    /** Where the run of joiners (`_`, `-`, spaces, `%20`) that ends at [dateStart] begins; [dateStart] when there is none. */
    private fun joinerStart(message: String, dateStart: Int, cursor: Int): Int {
        var i = dateStart
        while (i > cursor) {
            when {
                message[i - 1] in JOINER_CHARS -> i--
                i - 3 >= cursor && message.regionMatches(i - 3, "%20", 0, 3) -> i -= 3
                else -> break
            }
        }
        return i
    }

    private val JOINER_CHARS = setOf('_', '-', ' ')

    /** Characters that open a filename in a log line: quotes and path separators. */
    private val FILENAME_OPENERS = setOf('\'', '"', '`', '/', '\\')

    /**
     * Walks back from [joinIndex] (the `_` or `@` that ties a name to the rest of a filename) to where the name
     * begins: the nearest [NAME_BOUNDARY_CHARS], encoded URI separator, [cursor] or [MAX_NAME_RUN] characters
     * back. Returns [joinIndex] itself when there is no name. Redaction tokens are stepped over whole.
     *
     * Contact names hold brackets and apostrophes ("Mom (work)", "Mom's phone"), so a `(` closed later
     * in the name and an apostrophe between two letters are part of it, not where it starts.
     */
    private fun nameStart(message: String, joinIndex: Int, cursor: Int): Int {
        val floor = maxOf(cursor, joinIndex - MAX_NAME_RUN)
        var i = joinIndex
        var openBrackets = 0
        while (i > floor) {
            val c = message[i - 1]
            if (c == ']') {
                val tokenStart = REDACTED_TOKEN_SUFFIX.find(message.substring(floor, i))?.range?.first
                if (tokenStart != null) {
                    i = floor + tokenStart
                    continue
                }
            }
            if (c == ')') openBrackets++
            val insideName = (c == '(' && openBrackets > 0) || (c == '\'' && isApostrophe(message, i - 1))
            if (c == '(' && openBrackets > 0) openBrackets--
            if (!insideName && (c in NAME_BOUNDARY_CHARS || endsWithEncodedSeparator(message, i))) break
            i--
        }
        return i
    }

    /** True when the `'` at [index] sits between two letters, as in "Mom's", rather than quoting something. */
    private fun isApostrophe(message: String, index: Int): Boolean =
        index > 0 && index + 1 < message.length && message[index - 1].isLetter() && message[index + 1].isLetter()

    /** True when `%2F` or `%3A` (a SAF URI's `/` and `:`) ends just before [end]. */
    private fun endsWithEncodedSeparator(message: String, end: Int): Boolean =
        end >= 3 && message.regionMatches(end - 3, "%2F", 0, 3, ignoreCase = true) ||
            end >= 3 && message.regionMatches(end - 3, "%3A", 0, 3, ignoreCase = true)

    /**
     * Rewrites the `_`-joined fields before a contact-first name's date: a number becomes
     * [PHONE_PLACEHOLDER], anything else a contact token, and an empty field (no contact for that call)
     * stays empty so the shape of the name survives.
     */
    private fun safePersonPrefix(prefix: String, salt: String?): String =
        PREFIX_FIELD_REGEX.findAll(prefix).joinToString("") { field ->
            val value = field.value
            val decoded = percentDecode(value).trim()
            when {
                value == "_" -> value
                isRedactedToken(value) -> value
                decoded.isEmpty() -> value
                PHONE_REGEX.matches(decoded) -> PHONE_PLACEHOLDER
                else -> personToken(value, salt)
            }
        }

    /**
     * Characters a log line puts around a filename or URI; a contact-first name never runs past one.
     * No `,`: contact names hold one ("Cohen, Mom"), and a log word taken with the name only costs prose.
     */
    private val NAME_BOUNDARY_CHARS = setOf('\'', '"', '`', '/', '\\', '\n', '\r', '\t', ':', '=', '(', '<', '>', ';')

    /** A redaction token ending the text, so the backward walk can step over it in one move. */
    private val REDACTED_TOKEN_SUFFIX = Regex("(?:\\[C:[0-9a-f]{$TOKEN_HEX_DIGITS}]|\\[PHONE_REDACTED]|\\[name])$")

    /**
     * The tail of an Honor-preset name (#56), from its `@` on: `@{number}_{yyyyMMddHHmmss}.{ext}`. The `@` and
     * the number's `+` may arrive percent-encoded inside a SAF URI, and the number may already be redacted.
     * The name in front is found by [nameStart], since nothing in it marks where it begins.
     */
    private val HONOR_NAME_REGEX = Regex(
        "(@|%40)" +                                          // 1: the separator, raw or URI-encoded
            "((?:(?:\\+|%2[Bb])?\\d+)|\\[PHONE_REDACTED])?" +   // 2: the number, if any
            "_(\\d{14})" +                                     // 3: yyyyMMddHHmmss
            "($EXTENSION_PATTERN)"                             // 4: file extension
    )

    /** One field of a contact-first prefix: an existing token, a `_`, or a run of anything else. */
    private val PREFIX_FIELD_REGEX = Regex("\\[C:[0-9a-f]{$TOKEN_HEX_DIGITS}]|\\[PHONE_REDACTED]|\\[name]|_|[^_\\[]+|\\[")

    /** Rebuilds one filename match with only its person-identifying field replaced. */
    private fun safeRecordingName(match: MatchResult, salt: String?): String {
        val (stamp, marker, joiner, who, extension) = match.destructured
        val safeWho = when {
            who.isEmpty() -> ""
            // Already redacted — a second pass over the same line must not move the token.
            isRedactedToken(who) -> who
            // No contact for this call, so the filename carries the number instead. Still a number.
            PHONE_REGEX.matches(who.trim()) -> PHONE_PLACEHOLDER
            else -> personToken(who, salt)
        }
        return stamp + marker + (if (safeWho.isEmpty()) "" else joiner + safeWho) + extension
    }

    /** A token this class already wrote, which a second pass leaves exactly as it is. */
    private fun isRedactedToken(value: String): Boolean =
        CONTACT_TOKEN_REGEX.matches(value) || value == PHONE_PLACEHOLDER || value == NAME_PLACEHOLDER

    /** [contactToken] with a salt; [NAME_PLACEHOLDER] without one. */
    private fun personToken(name: String, salt: String?): String = if (salt == null) NAME_PLACEHOLDER else contactToken(name, salt)

    /**
     * The stable pseudonym for one contact name: `[C:7f3a]`.
     *
     * Salted, and that is the whole point. The space of contact names is tiny — a bare hash of "Mum"
     * or of any name in a phone book is reversed by a dictionary in seconds, which would make the
     * token no better than printing the name. Mixing in a random per-install value makes the tokens
     * stable for one user (so their own reports correlate with each other) and meaningless to anyone
     * comparing across users, which is the property a public issue tracker needs.
     *
     * **If the salt is lost the tokens change.** That is acceptable: the salt lives in preferences and
     * is lost only on uninstall/clear-data, which also throws away the log the tokens appeared in.
     * Old tokens simply stop matching new ones; nothing breaks and nothing leaks.
     *
     * Names are percent-decoded, trimmed and lower-cased first so that one person stays one token: the
     * same contact reaches the log as `John Doe` from a filename and as `John%20Doe` from a SAF URI,
     * and two tokens for one person would defeat the point of having a token at all.
     */
    fun contactToken(name: String, salt: String): String {
        val normalised = percentDecode(name).trim().lowercase()
        val digest = MessageDigest.getInstance("SHA-256")
            // NUL separator, not a space or a dash: both halves can contain either, and a
            // separator that can occur in the name would let two different (salt, name) pairs
            // hash to the same token.
            .digest("$salt\u0000$normalised".toByteArray(Charsets.UTF_8))
        val hex = buildString(TOKEN_HEX_DIGITS) {
            for (i in 0 until (TOKEN_HEX_DIGITS + 1) / 2) {
                val b = digest[i].toInt() and 0xFF
                append(HEX[b ushr 4])
                append(HEX[b and 0x0F])
            }
        }
        return "[C:${hex.take(TOKEN_HEX_DIGITS)}]"
    }

    private const val HEX = "0123456789abcdef"

    /**
     * Turns `%XX` escapes back into the characters they stand for, so the URI form of a name hashes to
     * the same token as the plain form.
     *
     * Hand-rolled rather than `URLDecoder`, which also turns `+` into a space (wrong outside a form
     * body) and throws on a stray `%`. Escapes are collected as *bytes* before decoding, because a
     * Hebrew name arrives as a run of them (`%D7%99%D7%A6…`) and decoding one at a time would produce
     * mojibake and, worse, a token that changed with the encoding. Anything malformed is passed
     * through untouched: a name that fails to decode must still be replaced, never printed.
     */
    private fun percentDecode(value: String): String {
        if (!value.contains('%')) return value
        val out = StringBuilder(value.length)
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < value.length) {
            val hi = if (i + 2 < value.length && value[i] == '%') hexValue(value[i + 1]) else -1
            val lo = if (hi >= 0) hexValue(value[i + 2]) else -1
            if (lo >= 0) {
                bytes.write((hi shl 4) or lo)
                i += 3
                continue
            }
            if (bytes.size() > 0) {
                out.append(String(bytes.toByteArray(), Charsets.UTF_8))
                bytes.reset()
            }
            out.append(value[i])
            i++
        }
        if (bytes.size() > 0) out.append(String(bytes.toByteArray(), Charsets.UTF_8))
        return out.toString()
    }

    private fun hexValue(c: Char): Int = HEX.indexOf(c.lowercaseChar())
}
