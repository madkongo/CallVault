/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import com.baba.callvault.data.merge.AppCallResumeMatcher.Call
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit #7: a phone call answered during an app call ends the app recording and the app call goes on in a new file. Parts
 * of ONE conversation are found by what happened between them: the same app and contact, with a carrier call exactly in the gap.
 */
class AppCallResumeMatcherTest {

    private val minute = 60_000L
    private val now = 100 * minute

    private fun app(name: String, start: Long, end: Long?, app: String = "WhatsApp", contact: String? = "Dana") =
        Call(name, start, end, app, contact, isCarrier = false)

    private fun phone(name: String, start: Long, end: Long?) = Call(name, start, end, null, null, isCarrier = true)

    /** A 10:00-10:10 app call, a 10:10-10:15 phone call, the app call back from 10:15. */
    private val partA = app("a", 90 * minute, 90 * minute + 10 * minute)
    private val phoneCall = phone("c", 90 * minute + 10 * minute, 90 * minute + 15 * minute)
    private val partB = app("b", 90 * minute + 15 * minute + 5_000L, 90 * minute + 25 * minute)

    private fun pairs(vararg calls: Call, skip: Set<String> = emptySet()) =
        AppCallResumeMatcher.pairs(calls.toList(), now, skip).map { it.first to it.then }

    @Test
    fun `two parts of one app call with the phone call between them are one conversation`() {
        assertEquals(listOf("a" to "b"), pairs(partA, phoneCall, partB))
    }

    @Test
    fun `the order of the list does not matter`() {
        assertEquals(listOf("a" to "b"), pairs(partB, phoneCall, partA))
    }

    @Test
    fun `without a phone call in the gap nothing is paired`() {
        assertTrue(pairs(partA, partB).isEmpty())
    }

    @Test
    fun `a phone call that is not in the gap does not pair`() {
        val elsewhere = phone("c", 10 * minute, 12 * minute)
        assertTrue(pairs(partA, elsewhere, partB).isEmpty())
    }

    @Test
    fun `another app or another contact is another conversation`() {
        assertTrue(pairs(partA, phoneCall, partB.copy(app = "Telegram")).isEmpty())
        assertTrue(pairs(partA, phoneCall, partB.copy(contact = "Sam")).isEmpty())
    }

    @Test
    fun `a call with no contact is never paired, there is nothing to say it is the same person`() {
        assertTrue(pairs(partA.copy(contact = null), phoneCall, partB.copy(contact = null)).isEmpty())
        assertTrue(pairs(partA.copy(contact = " "), phoneCall, partB.copy(contact = " ")).isEmpty())
    }

    @Test
    fun `the contact and the app compare without regard to case`() {
        assertEquals(listOf("a" to "b"), pairs(partA, phoneCall, partB.copy(app = "whatsapp", contact = "DANA")))
    }

    @Test
    fun `the app call must resume soon after the phone call, not hours later`() {
        val late = partB.copy(startMs = phoneCall.endMs!! + 30 * minute, endMs = phoneCall.endMs!! + 40 * minute)
        assertTrue(pairs(partA, phoneCall, late).isEmpty())
    }

    @Test
    fun `the phone call must start when the app part ended, not long after`() {
        val farPhone = phone("c", partA.endMs!! + 10 * minute, partA.endMs!! + 12 * minute)
        val b = partB.copy(startMs = farPhone.endMs!! + 5_000L)
        assertTrue(pairs(partA, farPhone, b).isEmpty())
    }

    @Test
    fun `a part with an unknown length is never paired`() {
        assertTrue(pairs(partA.copy(endMs = null), phoneCall, partB).isEmpty())
        assertTrue(pairs(partA, phoneCall.copy(endMs = null), partB).isEmpty())
    }

    @Test
    fun `old calls are left alone, only a recent resumption is merged`() {
        val longAgo = 3 * 24 * 60 * minute
        val oldA = partA.copy(startMs = partA.startMs - longAgo, endMs = partA.endMs!! - longAgo)
        val oldC = phoneCall.copy(startMs = phoneCall.startMs - longAgo, endMs = phoneCall.endMs!! - longAgo)
        val oldB = partB.copy(startMs = partB.startMs - longAgo, endMs = partB.endMs!! - longAgo)
        assertTrue(pairs(oldA, oldC, oldB).isEmpty())
    }

    @Test
    fun `a skipped call (held, being transcribed, already tried) is not paired`() {
        assertTrue(pairs(partA, phoneCall, partB, skip = setOf("b")).isEmpty())
        assertTrue(pairs(partA, phoneCall, partB, skip = setOf("a")).isEmpty())
    }

    @Test
    fun `two phone calls in the gap are not one clean interruption`() {
        val second = phone("c2", phoneCall.startMs + minute, phoneCall.endMs!! - minute)
        assertTrue(pairs(partA, phoneCall, second, partB).isEmpty())
    }

    @Test
    fun `a part is joined to one neighbour only`() {
        // A third app part right after B resumes after a second phone call: A+B and B+C would both claim B.
        val phone2 = phone("c2", partB.endMs!!, partB.endMs!! + 3 * minute)
        val partC = app("d", phone2.endMs!! + 3_000L, phone2.endMs!! + 8 * minute)
        assertEquals(listOf("a" to "b"), pairs(partA, phoneCall, partB, phone2, partC))
    }

    @Test
    fun `another app call with that contact in between is not one clean interruption`() {
        val between = app("m", phoneCall.endMs!! + 1_000L, phoneCall.endMs!! + 3_000L, app = "Telegram")
        assertTrue(pairs(partA, phoneCall, between, partB.copy(startMs = phoneCall.endMs!! + 20_000L)).isEmpty())
    }
}
