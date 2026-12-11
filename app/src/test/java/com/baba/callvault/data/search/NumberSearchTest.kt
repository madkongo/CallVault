/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.search

import com.baba.callvault.utils.HomeRegion
import com.google.i18n.phonenumbers.PhoneNumberUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** G11 design note §3.3 (N2-107, N2-138, M7, L6, L9): every row of the table, through the real libphonenumber data. */
class NumberSearchTest {

    private val util = PhoneNumberUtil.getInstance()
    private fun sim(iso: String) = HomeRegion(iso, HomeRegion.Source.SIM)
    private val none = HomeRegion(null, HomeRegion.Source.NONE)
    private fun ctx(region: HomeRegion) = NumberSearch.contextFor(util, region)

    private fun finds(typed: String, stored: String, region: HomeRegion): Boolean {
        val v = NumberSearch.variants(typed, ctx(region))
        return NumberSearch.matches(com.baba.callvault.utils.PhoneNumberManager.asciiDigits(stored), v)
    }

    @Test fun `the region facts come from the library`() {
        assertEquals("972" to "0", ctx(sim("IL")).let { it.cc to it.ndd })
        assertEquals("7" to "8", ctx(sim("RU")).let { it.cc to it.ndd })
        assertEquals("36" to "06", ctx(sim("HU")).let { it.cc to it.ndd })
        assertEquals("1" to "1", ctx(sim("US")).let { it.cc to it.ndd })
        assertEquals("39" to null, ctx(sim("IT")).let { it.cc to it.ndd })
        assertEquals(null to null, ctx(none).let { it.cc to it.ndd })
        assertEquals(null to null, NumberSearch.contextFor(null, sim("IL")).let { it.cc to it.ndd })
    }

    @Test fun `IL national finds the international store`() = assertTrue(finds("0501234567", "+972501234567", sim("IL")))
    @Test fun `IL international finds the national store`() = assertTrue(finds("+972501234567", "0501234567", sim("IL")))
    @Test fun `RU national 8 finds the international store`() = assertTrue(finds("89121234567", "+79121234567", sim("RU")))
    @Test fun `RU international finds the national 8 store`() = assertTrue(finds("+79121234567", "89121234567", sim("RU")))
    @Test fun `HU national 06 finds the international store`() = assertTrue(finds("0612345678", "+3612345678", sim("HU")))
    @Test fun `a 00 international prefix is read as the plus`() = assertTrue(finds("00972501234567", "0501234567", sim("IL")))
    @Test fun `persian digits find ASCII digits`() = assertTrue(finds("۰۵۰۱۲۳", "0501234567", sim("IL")))
    @Test fun `IT keeps its leading zero as plain substring`() = assertTrue(finds("061234", "+39061234", sim("IT")))
    @Test fun `IT has no trunk guess`() {
        val v = NumberSearch.variants("061234", ctx(sim("IT")))
        assertEquals(listOf("061234"), v.values)
        assertFalse(v.assumedTrunkZero)
    }

    @Test fun `region none falls back to a leading 0 and says so`() {
        val v = NumberSearch.variants("0501234567", ctx(none))
        assertTrue(NumberSearch.matches("972501234567", v))
        assertTrue(v.assumedTrunkZero)
    }

    @Test fun `region none does not guess an 8 trunk`() = assertFalse(finds("89121234567", "+79121234567", none))

    @Test fun `a short number is plain substring`() {
        assertEquals(listOf("123"), NumberSearch.variants("123", ctx(sim("IL"))).values)
        assertTrue(finds("123", "0501234567", sim("IL")))
        assertFalse(finds("123", "0509999999", sim("IL")))
    }

    @Test fun `a trunk prefix leaves at least four digits`() {
        assertEquals(listOf("0123"), NumberSearch.variants("0123", ctx(sim("IL"))).values)
        assertEquals(listOf("01234", "1234"), NumberSearch.variants("01234", ctx(sim("IL"))).values)
    }

    @Test fun `a name is not a number query`() {
        assertTrue(NumberSearch.variants("dana", ctx(sim("IL"))).isEmpty)
        assertTrue(NumberSearch.variants("+-", ctx(sim("IL"))).isEmpty)
        assertFalse(NumberSearch.isNumberQuery("dana 050"))
    }

    @Test fun `the context follows the region`() {
        val il = ctx(sim("IL"))
        val ru = ctx(sim("RU"))
        assertNotEquals(il, ru)
        assertTrue(NumberSearch.matches("79121234567", NumberSearch.variants("89121234567", ru)))
        assertFalse(NumberSearch.matches("79121234567", NumberSearch.variants("89121234567", il)))
    }
}
