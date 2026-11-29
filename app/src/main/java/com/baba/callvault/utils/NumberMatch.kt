/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.baba.callvault.utils.safelog.templates.SessionLines
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.PhoneNumberManager.Companion.normalisePhoneNumber
import com.google.i18n.phonenumbers.NumberParseException
import com.google.i18n.phonenumbers.PhoneNumberUtil
import com.google.i18n.phonenumbers.PhoneNumberUtil.MatchType
import com.google.i18n.phonenumbers.Phonenumber

/**
 * The phone's home country for reading national numbers, and where it came from (G03 §3.1, R3-5).
 *
 * Only [Source.SIM] and [Source.NETWORK] are readings. [Source.LOCALE] is the phone's language setting: a guess, so
 * [NumberMatch] never lets it turn an answer into DIFFERENT.
 */
data class HomeRegion(val iso: String?, val source: Source) {
    /** STALE: the last known SIM/network country, past its age, kept as a guess until the IO refresh lands (r3 M2). */
    enum class Source { SIM, NETWORK, LOCALE, NONE, STALE }

    /** For the always-on rule line: `IL(sim)`, `US(locale)`, `none`. Never a number. */
    val label: String
        get() = if (iso.isNullOrBlank() || source == Source.NONE) "none" else "${iso.uppercase()}(${source.name.lowercase()})"

    /** A region read from the SIM or the network; a locale is not one. */
    val isReading: Boolean get() = source == Source.SIM || source == Source.NETWORK
}

/**
 * Whether a listed number and a caller are the same line (#192, N2-009, M7; G03 design note §3.1).
 *
 * Three answers, because the callers act differently on doubt: "ignore selected" ignores only on [Result.SAME], and
 * "record only selected" skips only when every entry is [Result.DIFFERENT]. So every doubt is [Result.UNSURE], which
 * both callers turn into recording the call.
 *
 * Never across country codes (the old rule compared the last 9 digits, so +1 212… equalled +1 312…, and a GB number
 * equalled a FR one with the same tail). There is no fallback to that rule anywhere: a library that fails is UNSURE.
 *
 * Pure: the [PhoneNumberUtil] is passed in (production: [PhoneNumberManager]'s asset-loaded one; tests:
 * `PhoneNumberUtil.getInstance()`).
 */
object NumberMatch {

    enum class Result { SAME, DIFFERENT, UNSURE }

    /**
     * @param note an always-on line when the answer rests on a failure or a guess (no numbers in it), else null.
     * @param cold the answer is UNSURE only because the number data was not loaded yet on a no-load thread
     *   ([NumberDataGuard]); a caller may run the check again off the main thread.
     */
    data class Answer(val result: Result, val note: SafeLine? = null, val cold: Boolean = false)

    /** Below this many digits a number is a short code: equal digits or nothing (§3.1 step 2). */
    private const val SHORT_CODE_DIGITS = 6

    /** Step 5: a national number with up to this many more leading digits than the other (a trunk or area code). */
    private const val MAX_EXTRA_LEADING_DIGITS = 3

    /**
     * r2 B1-2: with no region known, two numbers whose last this many digits agree may be one line (a subscriber number
     * keeps at least 7 digits across its national and international forms), so DIFFERENT is not proven: UNSURE.
     */
    private const val NO_REGION_TAIL_DIGITS = 7

    /** The region the library uses for a side that starts with `+`: no default region, international only. */
    private const val NO_REGION = "ZZ"

    fun match(util: PhoneNumberUtil?, listed: String, caller: String, home: HomeRegion): Answer {
        if (util == null) return Answer(Result.UNSURE, SafeLine.of(SessionLines.MATCH_LIBRARY_NOT_LOADED))
        return try {
            val (result, usedRegion) = compare(util, Side.of(listed), Side.of(caller), home)
            // R3-5: a guessed region may give SAME or UNSURE, never DIFFERENT, once it was used to read a side.
            if (result == Result.DIFFERENT && usedRegion && !home.isReading) {
                Answer(Result.UNSURE, SafeLine.of(SessionLines.MATCH_GUESS, Arg.region(home.label)))
            } else {
                Answer(result)
            }
        } catch (e: Exception) {
            // A no-load thread refused a load: not a failure, the data is simply not warm yet (G03-B r2, M1).
            if (NumberDataGuard.isCold(e)) return Answer(Result.UNSURE, SafeLine.of(SessionLines.MATCH_COLD), cold = true)
            // Metadata loads lazily from the app's assets, so a missing or unreadable file throws here, mid-call.
            Answer(Result.UNSURE, unavailable(e))
        } catch (e: LinkageError) {
            Answer(Result.UNSURE, unavailable(e))
        }
    }

    private fun unavailable(failure: Throwable) = SafeLine.of(SessionLines.MATCH_LIBRARY_UNAVAILABLE, Arg.cls(failure))

    /** One side: its ASCII digits, and whether it was written internationally (a leading `+`). */
    private class Side(val raw: String, val digits: String, val international: Boolean) {
        companion object {
            fun of(text: String): Side {
                val n = normalisePhoneNumber(text)
                return Side(n, n.removePrefix("+"), n.startsWith("+"))
            }
        }
    }

    /** @return the answer, and whether a national side was read in the home region. */
    private fun compare(util: PhoneNumberUtil, a: Side, b: Side, home: HomeRegion): Pair<Result, Boolean> {
        if (a.digits.isEmpty() || b.digits.isEmpty()) return Result.DIFFERENT to false
        // Step 2: short codes.
        if (a.digits.length < SHORT_CODE_DIGITS || b.digits.length < SHORT_CODE_DIGITS) {
            return (if (a.digits == b.digits) Result.SAME else Result.DIFFERENT) to false
        }
        // Step 3: a national side in the home region (a leading IDD such as 00 or 011 is the library's to read).
        val region = home.iso?.takeIf { it.isNotBlank() && home.source != HomeRegion.Source.NONE }?.uppercase()
        val pa = parse(util, a, region)
        val pb = parse(util, b, region)
        // r2 L1: the region counts as used once it was TRIED on a national side, even if that side then failed to parse.
        val hasNationalSide = !a.international || !b.international
        val usedRegion = region != null && hasNationalSide
        // Step 4: both read.
        if (pa != null && pb != null) return bothParsed(util, pa, pb) to usedRegion
        // Step 5: one side unread.
        val result = oneUnparsed(util, a, b, pa, pb)
        // r2 B1-2: with no region at all, a national side may be the same line written with or without its country code
        // (00972…, 972…, 05…); sharing the last 7 digits is then UNSURE (record), never DIFFERENT.
        if (result == Result.DIFFERENT && region == null && hasNationalSide && sameTail(a.digits, b.digits)) {
            return Result.UNSURE to usedRegion
        }
        return result to usedRegion
    }

    /** Both at least [NO_REGION_TAIL_DIGITS] long and equal in their last [NO_REGION_TAIL_DIGITS] digits. */
    private fun sameTail(a: String, b: String) =
        a.length >= NO_REGION_TAIL_DIGITS && b.length >= NO_REGION_TAIL_DIGITS && a.takeLast(NO_REGION_TAIL_DIGITS) == b.takeLast(NO_REGION_TAIL_DIGITS)

    private fun parse(util: PhoneNumberUtil, side: Side, region: String?): Phonenumber.PhoneNumber? = try {
        when {
            side.international -> util.parse(side.raw, NO_REGION)
            region != null -> util.parse(side.raw, region)
            else -> null
        }
    } catch (_: NumberParseException) {
        null
    }

    private fun bothParsed(util: PhoneNumberUtil, a: Phonenumber.PhoneNumber, b: Phonenumber.PhoneNumber): Result {
        if (a.countryCode != b.countryCode) return Result.DIFFERENT
        // The national significant number keeps Italy's leading zero.
        val na = util.getNationalSignificantNumber(a)
        val nb = util.getNationalSignificantNumber(b)
        // R3-4: an invalid side changes nothing by itself; it is still SAME only on equal digits.
        return when {
            na == nb -> Result.SAME
            isProperSuffix(na, nb) || isProperSuffix(nb, na) -> Result.UNSURE
            else -> Result.DIFFERENT
        }
    }

    private fun oneUnparsed(
        util: PhoneNumberUtil, a: Side, b: Side, pa: Phonenumber.PhoneNumber?, pb: Phonenumber.PhoneNumber?,
    ): Result {
        val intl = when {
            pa != null && a.international -> pa to b
            pb != null && b.international -> pb to a
            else -> null
        }
        if (intl != null) {
            // The library would read the national side in the international side's country (the M7 trap), so a
            // match is only ever UNSURE.
            return when (util.isNumberMatch(intl.first, intl.second.raw)) {
                MatchType.EXACT_MATCH, MatchType.NSN_MATCH, MatchType.SHORT_NSN_MATCH -> Result.UNSURE
                MatchType.NO_MATCH, MatchType.NOT_A_NUMBER, null -> Result.DIFFERENT
            }
        }
        return when {
            a.digits == b.digits -> Result.SAME
            longerByLeadingDigits(a.digits, b.digits) || longerByLeadingDigits(b.digits, a.digits) -> Result.UNSURE
            else -> Result.DIFFERENT
        }
    }

    private fun isProperSuffix(short: String, long: String) = short.length < long.length && long.endsWith(short)

    private fun longerByLeadingDigits(short: String, long: String) =
        isProperSuffix(short, long) && long.length - short.length <= MAX_EXTRA_LEADING_DIGITS
}
