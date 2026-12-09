/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import com.baba.callvault.data.search.NumberSearch
import com.baba.callvault.utils.HomeRegion
import com.google.i18n.phonenumbers.PhoneNumberUtil
import org.junit.Assert.assertEquals
import org.junit.Test

/** The waiting-calls screen's search, filter and sort (owner's option A, 2.5.2): pure, no Android. */
class WaitlistQueryTest {

    private val il = NumberSearch.contextFor(PhoneNumberUtil.getInstance(), HomeRegion("IL", HomeRegion.Source.SIM))

    private val dana = call("dana.ogg", who = "Dana Levi", number = "+972501234567", dir = WaitDirection.INCOMING, at = 9, secs = 28)
    private val danaOut = call("dana2.ogg", who = "Dana Levi", number = "0501234567", dir = WaitDirection.OUTGOING, at = 8, secs = 9)
    private val stranger = call("x.ogg", who = null, number = "0521234567", dir = WaitDirection.INCOMING, at = 7, secs = 903)
    private val avi = call("avi.ogg", who = "Avi Cohen", number = "+972541112222", dir = WaitDirection.OUTGOING, at = 6, secs = 633)
    private val app = call("wa.ogg", who = null, number = null, dir = null, at = 5, secs = 0)
    private val all = listOf(avi, stranger, dana, app, danaOut)

    private fun call(name: String, who: String?, number: String?, dir: WaitDirection?, at: Long, secs: Long) =
        WaitCall(name = name, who = who, number = number, app = null, direction = dir, startedAtMs = at * 1_000, durationMs = secs * 1_000, decideAtMs = null)

    private fun names(view: WaitView) = WaitlistQuery.shown(all, view, il).map { it.name }

    @Test
    fun `newest first is the default, and each sort orders as it says`() {
        assertEquals(listOf("dana.ogg", "dana2.ogg", "x.ogg", "avi.ogg", "wa.ogg"), names(WaitView()))
        assertEquals(listOf("wa.ogg", "avi.ogg", "x.ogg", "dana2.ogg", "dana.ogg"), names(WaitView(sort = WaitSort.OLDEST)))
        assertEquals(listOf("x.ogg", "avi.ogg", "dana.ogg", "dana2.ogg", "wa.ogg"), names(WaitView(sort = WaitSort.LONGEST)))
        assertEquals("an unknown length sorts as the shortest", listOf("wa.ogg", "dana2.ogg", "dana.ogg", "avi.ogg", "x.ogg"), names(WaitView(sort = WaitSort.SHORTEST)))
    }

    @Test
    fun `the sort toggle cycles through the four orders`() {
        assertEquals(WaitSort.OLDEST, WaitSort.NEWEST.next())
        assertEquals(WaitSort.LONGEST, WaitSort.OLDEST.next())
        assertEquals(WaitSort.SHORTEST, WaitSort.LONGEST.next())
        assertEquals(WaitSort.NEWEST, WaitSort.SHORTEST.next())
    }

    @Test
    fun `filters keep only incoming, outgoing or calls with no contact`() {
        assertEquals(listOf("dana.ogg", "x.ogg"), names(WaitView(filter = WaitFilter.INCOMING)))
        assertEquals(listOf("dana2.ogg", "avi.ogg"), names(WaitView(filter = WaitFilter.OUTGOING)))
        assertEquals(listOf("x.ogg", "wa.ogg"), names(WaitView(filter = WaitFilter.NO_CONTACT)))
    }

    @Test
    fun `a name matches in any case and any part`() {
        assertEquals(listOf("dana.ogg", "dana2.ogg"), names(WaitView(query = "dANA")))
        assertEquals(listOf("avi.ogg"), names(WaitView(query = " cohen ")))
        assertEquals(emptyList<String>(), names(WaitView(query = "nobody")))
    }

    @Test
    fun `a typed number finds the call in its national and international forms`() {
        assertEquals("national typed, international and national stored", listOf("dana.ogg", "dana2.ogg"), names(WaitView(query = "050-123-4567")))
        assertEquals("international typed", listOf("dana.ogg", "dana2.ogg"), names(WaitView(query = "+972 50 123 4567")))
        assertEquals("00 + country code typed", listOf("dana.ogg", "dana2.ogg"), names(WaitView(query = "00972501234567")))
        assertEquals("a part of the number", listOf("x.ogg"), names(WaitView(query = "52123")))
    }

    @Test
    fun `digits of other scripts match the same number`() {
        assertEquals("Arabic-Indic", listOf("dana.ogg", "dana2.ogg"), names(WaitView(query = "٠٥٠١٢٣٤٥٦٧")))
        assertEquals("Persian", listOf("dana.ogg", "dana2.ogg"), names(WaitView(query = "۰۵۰۱۲۳۴۵۶۷")))
        assertEquals("Bengali", listOf("dana.ogg", "dana2.ogg"), names(WaitView(query = "০৫০১২৩৪৫৬৭")))
    }

    @Test
    fun `search and filter combine`() {
        assertEquals(listOf("dana2.ogg"), names(WaitView(query = "dana", filter = WaitFilter.OUTGOING)))
        assertEquals(listOf("x.ogg"), names(WaitView(query = "052", filter = WaitFilter.NO_CONTACT)))
    }

    @Test
    fun `with no number library a typed number still matches its own digits`() {
        val bare = NumberSearch.contextFor(null, HomeRegion(null, HomeRegion.Source.NONE))
        assertEquals(listOf("x.ogg"), WaitlistQuery.shown(all, WaitView(query = "0521234567"), bare).map { it.name })
    }
}
