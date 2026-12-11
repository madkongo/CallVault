/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.baba.callvault.utils.NumberMatch.Result.DIFFERENT
import com.baba.callvault.utils.NumberMatch.Result.SAME
import com.baba.callvault.utils.NumberMatch.Result.UNSURE
import com.google.i18n.phonenumbers.MetadataLoader
import com.google.i18n.phonenumbers.PhoneNumberUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #192, N2-009, M7, R3-4, R3-5 (G03 design note §3.1 and §8): one region-aware matcher that never matches across
 * country codes and answers SAME, DIFFERENT or UNSURE. Rows are the note's table, in order.
 */
class NumberMatchTest {

    private val util = PhoneNumberUtil.getInstance()
    private fun sim(iso: String) = HomeRegion(iso, HomeRegion.Source.SIM)
    private val none = HomeRegion(null, HomeRegion.Source.NONE)

    private fun m(listed: String, caller: String, home: HomeRegion) = NumberMatch.match(util, listed, caller, home).result

    @Test fun `US different area codes are different (N2-009)`() = assertEquals(DIFFERENT, m("+12125551234", "+13125551234", sim("US")))
    @Test fun `US national with punctuation equals the international caller`() = assertEquals(SAME, m("(212) 555-1234", "+12125551234", sim("US")))
    @Test fun `US trunk prefix 1 is read as the national prefix`() = assertEquals(SAME, m("1-212-555-1234", "+1 212 555 1234", sim("US")))
    @Test fun `US national different area codes are different`() = assertEquals(DIFFERENT, m("212-555-1234", "312-555-1234", sim("US")))
    @Test fun `different country codes are never the same (M7)`() = assertEquals(DIFFERENT, m("212-555-1234", "+44 212 555 1234", sim("US")))
    @Test fun `a local number saved without its area code is unsure (M2)`() = assertEquals(UNSURE, m("555-1234", "+12125551234", sim("US")))
    @Test fun `an invalid entry unrelated to the caller is different (R3-4)`() = assertEquals(DIFFERENT, m("212555", "+13105559876", sim("US")))
    @Test fun `an invalid entry that is a suffix of the caller is unsure (R3-4)`() = assertEquals(UNSURE, m("555123", "+12125555123", sim("US")))
    @Test fun `IL national mobile with spaces equals the international caller`() = assertEquals(SAME, m("050-000 0000", "+972500000000", sim("IL")))
    @Test fun `IL national equals the formatted international caller`() = assertEquals(SAME, m("0500000000", "+972 50-000-0000", sim("IL")))
    @Test fun `IL different mobiles are different`() = assertEquals(DIFFERENT, m("+972500000000", "+972520000000", sim("IL")))
    @Test fun `IL landline equals its international form`() = assertEquals(SAME, m("03-1234567", "+97231234567", sim("IL")))
    @Test fun `no home region and a national entry against an international caller is unsure (M7)`() =
        assertEquals(UNSURE, m("0500000000", "+972500000000", none))
    @Test fun `no home region and two unrelated national numbers are different`() = assertEquals(DIFFERENT, m("0500000000", "0521234567", none))

    // --- r2 B1-2: no region known, at least one national side, the same last 7 digits: UNSURE (record) ----------------
    @Test fun `no region, an entry saved with 00 and the caller in national form are unsure (B1-2)`() =
        assertEquals(UNSURE, m("00972521234567", "0521234567", none))
    @Test fun `no region, an entry saved with the country code but no plus is unsure (B1-2)`() =
        assertEquals(UNSURE, m("972521234567", "0521234567", none))
    @Test fun `no region, two national numbers sharing the last 7 digits are unsure (the old table row flips, B1-2)`() =
        assertEquals(UNSURE, m("0500000000", "0520000000", none))
    @Test fun `no region, two international numbers with different country codes stay different`() =
        assertEquals(DIFFERENT, m("+12125551234", "+442125551234", none))
    @Test fun `no region, a national entry and an international caller with another tail stay different`() =
        assertEquals(DIFFERENT, m("0521234567", "+12125550000", none))

    // --- r2 L1: a guessed region that was tried on a national side and failed still counts as used -------------
    @Test fun `a guessed region that failed to read a national side never gives DIFFERENT (L1)`() =
        assertEquals(UNSURE, m("01199999999", "+972500000000", HomeRegion("US", HomeRegion.Source.LOCALE)))

    // --- r2 M1: cold number data on a no-load thread is UNSURE, loads nothing, and does not poison the library -----
    @Test fun `cold number data on a no-load thread is UNSURE, opens nothing, and is warm afterwards`() {
        val opens = mutableListOf<String>()
        val util = PhoneNumberUtil.createInstance(
            NumberDataGuard.loader { file ->
                opens += Thread.currentThread().name
                javaClass.getResourceAsStream("/com/google/i18n/phonenumbers/data/$file")!!
            },
        )
        val before = opens.size
        val cold = NumberDataGuard.withoutLoading { NumberMatch.match(util, "050-000 0000", "+972500000000", sim("IL")) }
        assertEquals(UNSURE, cold.result)
        assertTrue(cold.cold)
        assertEquals("number match: number data not loaded yet; unsure", cold.note?.render())
        assertEquals(before, opens.size) // nothing was read on the calling thread
        assertTrue(NumberDataGuard.drainCold().isNotEmpty()) // the region is queued for the IO warm-up
        // Not poisoned: the same library loads normally where loading is allowed.
        assertEquals(SAME, NumberMatch.match(util, "050-000 0000", "+972500000000", sim("IL")).result)
        assertTrue(opens.size > before)
    }
    @Test fun `IN numbers differing in one digit are different`() = assertEquals(DIFFERENT, m("+919812345678", "+918812345678", sim("IN")))
    @Test fun `GB and FR numbers sharing a tail are different`() = assertEquals(DIFFERENT, m("+447911123456", "+33791123456", sim("GB")))
    @Test fun `Persian digits match the ASCII caller (C81)`() = assertEquals(SAME, m("۰۵۰۰۰۰۰۰۰۰", "+972500000000", sim("IL")))
    @Test fun `short codes match only exactly`() {
        assertEquals(SAME, m("199", "199", sim("IL")))
        assertEquals(DIFFERENT, m("199", "1199", sim("IL")))
    }

    // --- R3-5 / brief correction B1: a guessed region, and a library that fails ---------------------------------

    @Test fun `a region from the locale only never gives DIFFERENT for a national side (R3-5)`() {
        // Post-boot: no SIM country yet, no network, the phone's language says US. The listed IL number would parse
        // as a US number and compare +1 against +972.
        val guessUs = HomeRegion("US", HomeRegion.Source.LOCALE)
        assertEquals(UNSURE, m("0500000000", "+972500000000", guessUs))
    }

    @Test fun `a guessed region still gives SAME`() {
        assertEquals(SAME, m("0500000000", "+972500000000", HomeRegion("IL", HomeRegion.Source.LOCALE)))
    }

    @Test fun `a guessed region that played no part leaves two international numbers different`() {
        assertEquals(DIFFERENT, m("+12125551234", "+13125551234", HomeRegion("US", HomeRegion.Source.LOCALE)))
    }

    @Test fun `metadata that fails to load is UNSURE with the exception class, never the old tail match`() {
        // An asset loader that throws, as PhoneNumberManager's does when a region's file is missing or unreadable.
        val broken = PhoneNumberUtil.createInstance(MetadataLoader { throw java.io.IOException("asset gone") })
        val answer = NumberMatch.match(broken, "050-000 0000", "+972500000000", sim("IL"))
        assertEquals(UNSURE, answer.result)
        assertNotNull(answer.note)
        assertTrue(answer.note!!.render(), answer.note!!.render().startsWith("number match: library unavailable ("))
    }

    @Test fun `no library at all is UNSURE`() {
        val answer = NumberMatch.match(null, "0500000000", "+972500000000", sim("IL"))
        assertEquals(UNSURE, answer.result)
        assertEquals("number match: library unavailable (not loaded)", answer.note?.render())
    }

    @Test fun `a blank listed entry never matches`() = assertEquals(DIFFERENT, m("", "+972500000000", sim("IL")))

    @Test fun `the region label carries its source`() {
        assertEquals("IL(sim)", sim("IL").label)
        assertEquals("US(locale)", HomeRegion("US", HomeRegion.Source.LOCALE).label)
        assertEquals("none", none.label)
    }
}
