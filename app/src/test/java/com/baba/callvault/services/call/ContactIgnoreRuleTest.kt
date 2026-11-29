/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import com.baba.callvault.data.AppPreferences.IgnoreContactsMode
import com.baba.callvault.utils.HomeRegion
import com.baba.callvault.utils.NumberMatch
import com.google.i18n.phonenumbers.MetadataLoader
import com.google.i18n.phonenumbers.PhoneNumberUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Whether a call is skipped because of who it is with.
 *
 * Extracted from `CallSessionManager` to be testable at all, and because the two ways to get it wrong
 * are asymmetric: **wrongly ignoring means a call is silently never recorded**, while wrongly recording
 * costs a file the user can delete. Every ambiguous case here therefore resolves to "record it".
 *
 * The lookup is passed in rather than reached for, so these tests do not need a contacts provider — and
 * so the throwing case, which is the one that caused the original bug, can actually be exercised.
 */
class ContactIgnoreRuleTest {

    private val neverAContact: () -> Boolean = { false }
    private val alwaysAContact: () -> Boolean = { true }

    private fun matcherIn(iso: String, util: PhoneNumberUtil? = PhoneNumberUtil.getInstance()) =
        ContactIgnoreRule.Matcher { listed, caller -> NumberMatch.match(util, listed, caller, HomeRegion(iso, HomeRegion.Source.SIM)) }

    private val il = matcherIn("IL")

    /** The rule as CallSessionManager calls it, with an Israeli SIM unless a test says otherwise. */
    private fun shouldIgnore(
        normalisedNumber: String,
        mode: IgnoreContactsMode,
        ignoredNumbers: Set<String>,
        isKnownContact: () -> Boolean,
        recordOnlyNumbers: Set<String> = emptySet(),
        matcher: ContactIgnoreRule.Matcher = il,
    ): Boolean = ContactIgnoreRule.decide(evidenceOf(normalisedNumber), mode, ignoredNumbers, isKnownContact, recordOnlyNumbers, matcher).ignore

    /** The old tests' blank number is a withheld one (the phone said so); #265's unread number has its own tests. */
    private fun evidenceOf(n: String): NumberEvidence = if (n.isBlank()) NumberEvidence.Withheld else NumberEvidence.Known(n)

    @Test
    fun `a blank number is never ignored`() {
        // Teams, withheld numbers and short codes arrive with nothing to match on. Previously this
        // built a PhoneLookup URI from an empty string and asked the provider about it.
        assertFalse(shouldIgnore("", IgnoreContactsMode.ALL, emptySet(), alwaysAContact))
        assertFalse(shouldIgnore("   ", IgnoreContactsMode.ALL, emptySet(), alwaysAContact))
    }

    @Test
    fun `a blank number is not matched by a blank entry in the ignore list`() {
        // A stray empty entry must not silently turn into "ignore every unidentified call".
        assertFalse(shouldIgnore("", IgnoreContactsMode.SELECTED, setOf(""), neverAContact))
    }

    @Test
    fun `a lookup that throws records the call rather than propagating`() {
        // The original defect: no try/catch around the contacts query, so a provider that objected
        // threw straight up through the call-state handler.
        val exploding: () -> Boolean = { throw IllegalArgumentException("provider said no") }

        assertFalse(shouldIgnore("+972500000000", IgnoreContactsMode.ALL, emptySet(), exploding))
    }

    @Test
    fun `mode NONE ignores nobody`() {
        assertFalse(shouldIgnore("+972500000000", IgnoreContactsMode.NONE, setOf("+972500000000"), alwaysAContact))
    }

    @Test
    fun `mode ALL ignores a number that is a contact`() {
        assertTrue(shouldIgnore("+972500000000", IgnoreContactsMode.ALL, emptySet(), alwaysAContact))
    }

    @Test
    fun `mode ALL records a number that is not a contact`() {
        assertFalse(shouldIgnore("+972500000000", IgnoreContactsMode.ALL, emptySet(), neverAContact))
    }

    @Test
    fun `mode SELECTED matches regardless of how the number was written`() {
        // The stored entry and the live number rarely agree on spacing, dashes or parentheses.
        assertTrue(
            shouldIgnore(
                "+972500000000",
                IgnoreContactsMode.SELECTED,
                setOf("+972 50-000-0000"),
                neverAContact,
            )
        )
    }

    @Test
    fun `mode SELECTED matches a contact saved in national form against the international caller (C45)`() {
        // The address book has "050-000 0000"; telephony reports "+972500000000". Missing this match
        // records a call the user asked to ignore.
        assertTrue(
            shouldIgnore(
                "+972500000000", IgnoreContactsMode.SELECTED, setOf("050-000 0000"), neverAContact,
            )
        )
        assertTrue(
            shouldIgnore(
                "0500000000", IgnoreContactsMode.SELECTED, setOf("+972 50-000-0000"), neverAContact,
            )
        )
    }

    @Test
    fun `mode SELECTED does not match a different number or a short code by its tail (C45)`() {
        assertFalse(
            shouldIgnore(
                "+972500000001", IgnoreContactsMode.SELECTED, setOf("050-000 0000"), neverAContact,
            )
        )
        assertFalse(
            shouldIgnore("1234", IgnoreContactsMode.SELECTED, setOf("+97221234"), neverAContact)
        )
        assertTrue(
            shouldIgnore("1234", IgnoreContactsMode.SELECTED, setOf("1234"), neverAContact)
        )
    }

    @Test
    fun `a contact saved with Persian or Arabic-Indic digits matches the ASCII caller (C81)`() {
        val persian = "۰۵۰-۰۰۰ ۰۰۰۰" // 050-000 0000
        val arabicIndic = "+٩٧٢ ٥٠٠٠٠٠٠٠٠"
        assertTrue(shouldIgnore("+972500000000", IgnoreContactsMode.SELECTED, setOf(persian), neverAContact))
        assertTrue(shouldIgnore("+972500000000", IgnoreContactsMode.SELECTED, setOf(arabicIndic), neverAContact))
        assertFalse(
            shouldIgnore(
                "+972500000000", IgnoreContactsMode.ONLY_SELECTED, emptySet(), neverAContact, recordOnlyNumbers = setOf(persian),
            )
        )
    }

    @Test
    fun `an un-normalised caller with Unicode digits still matches (C81)`() {
        // The app-call path hands the matcher a caller that was never normalised.
        assertTrue(shouldIgnore("۹۷۲۵۰۰۰۰۰۰۰۰".let { "+$it" }, IgnoreContactsMode.SELECTED, setOf("+972500000000"), neverAContact))
    }

    // --- #192, N2-009, M2: the region-aware matcher, in the record direction -------------------------------------

    @Test
    fun `mode SELECTED no longer ignores a US number that only shares the last nine digits (N2-009)`() {
        val us = matcherIn("US")
        assertFalse(shouldIgnore("+13125551234", IgnoreContactsMode.SELECTED, setOf("+12125551234"), neverAContact, matcher = us))
        assertTrue(shouldIgnore("+12125551234", IgnoreContactsMode.SELECTED, setOf("(212) 555-1234"), neverAContact, matcher = us))
    }

    @Test
    fun `mode ONLY_SELECTED no longer records a caller from another country with the same tail (#192)`() {
        assertTrue(
            shouldIgnore("+33791123456", IgnoreContactsMode.ONLY_SELECTED, emptySet(), neverAContact,
                recordOnlyNumbers = setOf("+447911123456"), matcher = matcherIn("GB"))
        )
    }

    @Test
    fun `mode ONLY_SELECTED records an UNSURE match and says so (M2)`() {
        val d = ContactIgnoreRule.decide(
            NumberEvidence.Known("+12125551234"), IgnoreContactsMode.ONLY_SELECTED, emptySet(), neverAContact,
            recordOnlyNumbers = setOf("555-1234"), matcher = matcherIn("US"),
        )
        assertFalse(d.ignore)
        assertEquals(listOf("record-only: match unsure"), d.lines.map { it.render() })
    }

    @Test
    fun `mode SELECTED records an UNSURE match and says so`() {
        val d = ContactIgnoreRule.decide(
            NumberEvidence.Known("+12125551234"), IgnoreContactsMode.SELECTED, setOf("555-1234"), neverAContact, matcher = matcherIn("US"),
        )
        assertFalse(d.ignore)
        assertEquals(listOf("rule ignore-selected: match unsure; recorded"), d.lines.map { it.render() })
    }

    @Test
    fun `a matcher whose library fails records the call under ONLY_SELECTED, with the library line`() {
        val broken = PhoneNumberUtil.createInstance(MetadataLoader { throw java.io.IOException("asset gone") })
        val d = ContactIgnoreRule.decide(
            NumberEvidence.Known("+972500000000"), IgnoreContactsMode.ONLY_SELECTED, emptySet(), neverAContact,
            recordOnlyNumbers = setOf("050-000 0000"), matcher = matcherIn("IL", broken),
        )
        assertFalse(d.ignore)
        assertTrue(d.lines.toString(), d.lines.any { it.render().startsWith("number match: library unavailable (") })
        assertTrue(d.lines.map { it.render() }.contains("record-only: match unsure"))
    }

    @Test
    fun `a matcher whose library fails never ignores under SELECTED`() {
        val d = ContactIgnoreRule.decide(
            NumberEvidence.Known("+972500000000"), IgnoreContactsMode.SELECTED, setOf("050-000 0000"), neverAContact, matcher = matcherIn("IL", null),
        )
        assertFalse(d.ignore)
    }

    @Test
    fun `a guessed region never makes a listed caller different under ONLY_SELECTED (R3-5)`() {
        val guessedUs = ContactIgnoreRule.Matcher { l, c ->
            NumberMatch.match(PhoneNumberUtil.getInstance(), l, c, HomeRegion("US", HomeRegion.Source.LOCALE))
        }
        assertFalse(
            shouldIgnore("+972500000000", IgnoreContactsMode.ONLY_SELECTED, emptySet(), neverAContact,
                recordOnlyNumbers = setOf("0500000000"), matcher = guessedUs)
        )
    }

    @Test
    fun `mode SELECTED does not consult the contacts provider at all`() {
        // A list of numbers is a list of numbers; touching contacts here would be a needless
        // permission dependency and a second way to throw.
        val exploding: () -> Boolean = { throw IllegalStateException("must not be called") }

        assertFalse(shouldIgnore("+972500000000", IgnoreContactsMode.SELECTED, emptySet(), exploding))
    }

    // --- #265: a number that was never read is not a withheld one ------------------------------------------------

    @Test
    fun `ONLY_SELECTED records a call whose number was never read, with a line`() {
        val d = ContactIgnoreRule.decide(
            NumberEvidence.Unknown(NumberEvidence.Why.NOT_YET), IgnoreContactsMode.ONLY_SELECTED, emptySet(), neverAContact,
            recordOnlyNumbers = setOf("+972500000000"), matcher = il,
        )
        assertFalse(d.ignore)
        assertEquals(listOf("rule record-only-selected not applied: number unknown(not_yet)"), d.lines.map { it.render() })
    }

    @Test
    fun `ONLY_SELECTED records a call when the call-log permission is missing`() {
        assertFalse(
            ContactIgnoreRule.decide(
                NumberEvidence.Unknown(NumberEvidence.Why.NO_PERMISSION), IgnoreContactsMode.ONLY_SELECTED, emptySet(),
                neverAContact, recordOnlyNumbers = setOf("+972500000000"), matcher = il,
            ).ignore
        )
    }

    @Test
    fun `ONLY_SELECTED still skips a withheld number (the owner's earlier decision)`() {
        assertTrue(
            ContactIgnoreRule.decide(
                NumberEvidence.Withheld, IgnoreContactsMode.ONLY_SELECTED, emptySet(), neverAContact,
                recordOnlyNumbers = setOf("+972500000000"), matcher = il,
            ).ignore
        )
    }

    @Test
    fun `ALL and SELECTED never ignore an unread number and never ask the provider`() {
        val exploding: () -> Boolean = { throw IllegalStateException("must not be called") }
        val unknown = NumberEvidence.Unknown(NumberEvidence.Why.NOT_PROVEN)
        assertFalse(ContactIgnoreRule.decide(unknown, IgnoreContactsMode.ALL, emptySet(), exploding, matcher = il).ignore)
        assertFalse(ContactIgnoreRule.decide(unknown, IgnoreContactsMode.SELECTED, setOf("+972500000000"), exploding, matcher = il).ignore)
    }

    // --- Record only selected contacts (user request, 2026-09-27) --------------------------------------
    //
    // The inverse of SELECTED: only the numbers on this list are recorded automatically; every other call
    // is offered with the Record button instead. Here "ignore" is the normal answer, so the asymmetry
    // above does not apply: a call that cannot be matched is not recorded automatically — the user asked
    // for these people only.

    @Test
    fun `mode ONLY_SELECTED records a number on the list`() {
        assertFalse(
            shouldIgnore(
                "+972500000000", IgnoreContactsMode.ONLY_SELECTED, emptySet(), neverAContact,
                recordOnlyNumbers = setOf("+972500000000"),
            )
        )
    }

    @Test
    fun `mode ONLY_SELECTED matches a list entry written differently`() {
        // The picker stores numbers as the address book has them — spaces, dashes, a national prefix —
        // while the phone reports the caller in international form. Missing that match would silently
        // leave unrecorded the very people the user chose, so the national number matches its
        // international form by its trailing digits.
        assertFalse(
            shouldIgnore(
                "+972500000000", IgnoreContactsMode.ONLY_SELECTED, emptySet(), neverAContact,
                recordOnlyNumbers = setOf("050-000 0000"),
            )
        )
        assertFalse(
            shouldIgnore(
                "0500000000", IgnoreContactsMode.ONLY_SELECTED, emptySet(), neverAContact,
                recordOnlyNumbers = setOf("+972 50-000-0000"),
            )
        )
    }

    @Test
    fun `mode ONLY_SELECTED does not match short codes by their tail`() {
        // Trailing-digit matching is for full numbers only; "1234" must not match "+97221234".
        assertTrue(
            shouldIgnore(
                "1234", IgnoreContactsMode.ONLY_SELECTED, emptySet(), neverAContact,
                recordOnlyNumbers = setOf("+97221234"),
            )
        )
    }

    @Test
    fun `mode ONLY_SELECTED skips a number that is not on the list`() {
        assertTrue(
            shouldIgnore(
                "+972500000001", IgnoreContactsMode.ONLY_SELECTED, emptySet(), alwaysAContact,
                recordOnlyNumbers = setOf("+972500000000"),
            )
        )
    }

    @Test
    fun `mode ONLY_SELECTED with an empty list records nobody automatically`() {
        assertTrue(
            shouldIgnore("+972500000000", IgnoreContactsMode.ONLY_SELECTED, emptySet(), alwaysAContact)
        )
    }

    @Test
    fun `mode ONLY_SELECTED skips a call with no number, which can never be on the list`() {
        assertTrue(
            shouldIgnore("", IgnoreContactsMode.ONLY_SELECTED, emptySet(), neverAContact,
                recordOnlyNumbers = setOf("", "+972500000000"))
        )
    }

    @Test
    fun `mode ONLY_SELECTED ignores the skip list entirely`() {
        // Two lists, one per mode, so switching modes can never silently invert what a list means.
        assertTrue(
            shouldIgnore(
                "+972500000000", IgnoreContactsMode.ONLY_SELECTED, setOf("+972500000000"), neverAContact,
            )
        )
    }

    @Test
    fun `the record-only list means nothing in the other modes`() {
        val onlyList = setOf("+972500000000")
        assertFalse(shouldIgnore("+972500000001", IgnoreContactsMode.NONE, emptySet(), neverAContact, onlyList))
        assertFalse(shouldIgnore("+972500000001", IgnoreContactsMode.SELECTED, emptySet(), neverAContact, onlyList))
    }
}

