/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import com.baba.callvault.data.AppPreferences.IgnoreContactsMode
import com.baba.callvault.data.settings.FreezeWindowJudge.Call
import com.baba.callvault.data.settings.FreezeWindowJudge.Filters
import com.baba.callvault.data.settings.FreezeWindowJudge.Verdict
import com.baba.callvault.services.call.ContactIgnoreRule
import com.baba.callvault.utils.NumberMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G09-A F2: the window's calls are sorted by the list as it reads now; nothing is decided for the user. */
class FreezeWindowJudgeTest {

    private val same = ContactIgnoreRule.Matcher { listed, caller ->
        NumberMatch.Answer(if (listed == caller) NumberMatch.Result.SAME else NumberMatch.Result.DIFFERENT)
    }
    private val none = ContactFilter(IgnoreContactsMode.NONE, emptySet())
    private val noApp = AppFilter(emptySet(), false)

    private fun filters(incoming: ContactFilter = none, outgoing: ContactFilter = none, app: AppFilter = noApp) = Filters(incoming, outgoing, app)
    private fun call(number: String? = "+100", incoming: Boolean? = true, voip: String? = null, pkg: String? = null) =
        Call("c", 5L, number, incoming, voip, pkg)
    private fun verdict(c: Call, f: Filters, known: (String) -> Boolean = { false }) = FreezeWindowJudge.verdict(c, f, same, known)

    @Test
    fun `a number on the skip list would have been skipped and one off it would have been recorded`() {
        val f = filters(incoming = ContactFilter(IgnoreContactsMode.SELECTED, setOf("+100")))
        assertEquals(Verdict.WOULD_SKIP, verdict(call("+100"), f))
        assertEquals(Verdict.WOULD_RECORD, verdict(call("+200"), f))
    }

    @Test
    fun `record only selected skips a number off the list and records one on it`() {
        val f = filters(outgoing = ContactFilter(IgnoreContactsMode.ONLY_SELECTED, setOf("+100")))
        assertEquals(Verdict.WOULD_RECORD, verdict(call("+100", incoming = false), f))
        assertEquals(Verdict.WOULD_SKIP, verdict(call("+300", incoming = false), f))
    }

    @Test
    fun `a call with no number or no direction under an active filter cannot be told`() {
        val f = filters(incoming = ContactFilter(IgnoreContactsMode.SELECTED, setOf("+100")))
        assertEquals(Verdict.CANT_TELL, verdict(call(number = null), f))
        assertEquals(Verdict.CANT_TELL, verdict(call(incoming = null), f))
    }

    @Test
    fun `with both filters off every phone call would have been recorded, whatever it lacks`() {
        assertEquals(Verdict.WOULD_RECORD, verdict(call(number = null, incoming = null), filters()))
    }

    @Test
    fun `ignore all contacts asks the phone and a lookup that cannot answer is cant tell, never would record`() {
        val f = filters(incoming = ContactFilter(IgnoreContactsMode.ALL, emptySet()))
        assertEquals(Verdict.WOULD_SKIP, verdict(call(), f) { true })
        assertEquals(Verdict.WOULD_RECORD, verdict(call(), f) { false })
        assertEquals(Verdict.CANT_TELL, verdict(call(), f) { error("no contacts permission") })
    }

    @Test
    fun `an app call is recorded only when no app list and no contact switch could apply`() {
        assertEquals(Verdict.WOULD_RECORD, verdict(call(voip = "WhatsApp"), filters()))
        assertEquals(Verdict.CANT_TELL, verdict(call(voip = "WhatsApp"), filters(app = AppFilter(setOf("a.b"), false))))
        val activeContacts = ContactFilter(IgnoreContactsMode.SELECTED, setOf("+1"))
        assertEquals(Verdict.CANT_TELL, verdict(call(voip = "WhatsApp"), filters(incoming = activeContacts, app = AppFilter(emptySet(), true))))
    }

    @Test
    fun `an app call is matched by its package, not by the label in its name`() {
        val f = filters(app = AppFilter(setOf("com.whatsapp"), false))
        assertEquals(Verdict.WOULD_SKIP, verdict(call(voip = "WhatsApp", pkg = "com.whatsapp"), f))
        assertEquals(Verdict.WOULD_RECORD, verdict(call(voip = "Signal", pkg = "org.thoughtcrime.securesms"), f))
        // The label did not resolve to an installed package: with an app list that could name it, nothing is guessed.
        assertEquals(Verdict.CANT_TELL, verdict(call(voip = "Gone app", pkg = null), f))
    }

    @Test
    fun `an app call with the contact switch on is judged by the package first and by the contact filters only when one is active`() {
        val off = filters(app = AppFilter(emptySet(), true))
        assertEquals(Verdict.WOULD_RECORD, verdict(call(voip = "WhatsApp", pkg = "com.whatsapp"), off))
        val on = filters(incoming = ContactFilter(IgnoreContactsMode.ALL, emptySet()), app = AppFilter(setOf("com.whatsapp"), true))
        assertEquals(Verdict.WOULD_SKIP, verdict(call(voip = "WhatsApp", pkg = "com.whatsapp"), on))
        assertEquals(Verdict.CANT_TELL, verdict(call(voip = "Signal", pkg = "org.signal"), on))
    }

    @Test
    fun `the judgement counts and lists, and says whether anything needs a look`() {
        val f = filters(incoming = ContactFilter(IgnoreContactsMode.SELECTED, setOf("+100")))
        val j = FreezeWindowJudge.judge(listOf(call("+100"), call("+200"), call(null)), f, same) { false }
        assertEquals(1, j.wouldRecord)
        assertEquals(1, j.wouldSkip.size)
        assertEquals(1, j.cantTell.size)
        assertTrue(j.needsReview)
        assertFalse(FreezeWindowJudge.judge(listOf(call("+200")), f, same) { false }.needsReview)
    }

    @Test
    fun `an unreadable filter gives no filters, so nothing is judged by a guess`() {
        assertNull(FreezeWindowJudge.filtersOf(mapOf("ignore_contacts_mode_incoming" to 5)))
        assertTrue(FreezeWindowJudge.filtersOf(emptyMap<String, Any>()) != null)
    }

    @Test
    fun `the window is inclusive at both ends and open-ended while the filter is unknown`() {
        assertTrue(FreezeWindowJudge.inWindow(10, 10, 20))
        assertTrue(FreezeWindowJudge.inWindow(20, 10, 20))
        assertFalse(FreezeWindowJudge.inWindow(9, 10, 20))
        assertFalse(FreezeWindowJudge.inWindow(21, 10, 20))
        assertTrue(FreezeWindowJudge.inWindow(Long.MAX_VALUE, 10, null))
    }
}
