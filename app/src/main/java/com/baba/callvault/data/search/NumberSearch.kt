/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.search

import com.baba.callvault.utils.HomeRegion
import com.baba.callvault.utils.PhoneNumberManager
import com.google.i18n.phonenumbers.PhoneNumberUtil

/**
 * A typed number finds its call in either form (N2-107, N2-138 leftover; G11 design note §3.3).
 *
 * A call is saved as `+972501234567` or as `0501234567`, and a person types either. The typed digits stand for a set of
 * variants (the typed digits, the digits without the region's trunk prefix, the digits without the country code) and a
 * stored number matches when any variant is a substring of its ASCII digits. A filter only: an extra row is harmless, so
 * this is deliberately looser than [com.baba.callvault.utils.NumberMatch], which decides equality for the recording rules and is untouched.
 *
 * Pure. The library is passed in (production: [PhoneNumberManager]'s asset-loaded one, built off the main thread; a test: the stock one).
 * Nothing here logs: a typed number never reaches a log line.
 */
object NumberSearch {

    /** The region facts the variants need. [cc] and [ndd] are null when the region is unknown or the library is unavailable. */
    data class Context(val region: HomeRegion, val cc: String?, val ndd: String?) {
        /** No region is known, so the trunk prefix is a guess (the one case that logs, once per process). */
        val regionUnknown: Boolean get() = cc == null && ndd == null && (region.iso.isNullOrBlank() || region.source == HomeRegion.Source.NONE)
    }

    /** The digit strings to look for, and whether the `0` trunk-prefix guess made one of them. */
    data class Variants(val values: List<String>, val assumedTrunkZero: Boolean) {
        val isEmpty: Boolean get() = values.isEmpty()
    }

    /** What the typed line must look like to count as a number: digits and the punctuation a dialler accepts. */
    private const val DIALLER_PUNCTUATION = "+-() ."

    /** A trunk prefix is stripped only when this many digits remain, so a short typed prefix never becomes "anything". */
    private const val MIN_AFTER_TRUNK = 4

    /** A country code is stripped only when this many digits remain (a whole national number is longer). */
    private const val MIN_AFTER_COUNTRY = 6

    private const val INTERNATIONAL_00 = "00"
    private const val FALLBACK_TRUNK = "0"

    /** The context for [region], read from [util] (null: no library, so no cc and no ndd). */
    fun contextFor(util: PhoneNumberUtil?, region: HomeRegion): Context {
        val iso = region.iso?.takeIf { it.isNotBlank() && region.source != HomeRegion.Source.NONE }?.uppercase()
        if (util == null || iso == null) return Context(region, null, null)
        val cc = util.getCountryCodeForRegion(iso).takeIf { it > 0 }?.toString()
        val ndd = runCatching { util.getNddPrefixForRegion(iso, true) }.getOrNull()?.takeIf { it.isNotEmpty() }
        return Context(region, cc, ndd)
    }

    /** Whether [typed] is a number (digits and dialler punctuation, at least one digit) and not a name. */
    fun isNumberQuery(typed: String): Boolean =
        typed.isNotEmpty() && typed.all { it.isDigit() || it in DIALLER_PUNCTUATION } && PhoneNumberManager.asciiDigits(typed).isNotEmpty()

    /** The variants of [typed]: empty when it is not a number. */
    fun variants(typed: String, ctx: Context): Variants {
        if (!isNumberQuery(typed)) return Variants(emptyList(), false)
        val d = PhoneNumberManager.asciiDigits(typed)
        val out = LinkedHashSet<String>()
        out += d
        val ndd = ctx.ndd
        if (ndd != null && d.startsWith(ndd) && d.length - ndd.length >= MIN_AFTER_TRUNK) out += d.substring(ndd.length)
        val cc = ctx.cc
        if (cc != null) {
            val afterCountry = when {
                d.startsWith(INTERNATIONAL_00 + cc) -> d.substring(INTERNATIONAL_00.length + cc.length)
                d.startsWith(cc) -> d.substring(cc.length)
                else -> null
            }
            if (afterCountry != null && afterCountry.length >= MIN_AFTER_COUNTRY) out += afterCountry
        }
        var assumed = false
        if (ctx.regionUnknown && d.startsWith(FALLBACK_TRUNK) && d.length - FALLBACK_TRUNK.length >= MIN_AFTER_TRUNK) {
            assumed = out.add(d.substring(FALLBACK_TRUNK.length))
        }
        return Variants(out.toList(), assumed)
    }

    /** Whether the stored number's [storedDigits] (ASCII digits) hold any of [variants]. */
    fun matches(storedDigits: String, variants: Variants): Boolean = variants.values.any { storedDigits.contains(it) }
}
