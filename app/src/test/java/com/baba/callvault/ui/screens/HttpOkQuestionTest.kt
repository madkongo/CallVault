/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import com.baba.callvault.system.net.CleartextConsent.Status
import com.baba.callvault.testing.SourceBlock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * General r1 M3 (with M1): the per-connection Wi-Fi key asks again after a reconnect, and that re-ask is ONE tap on the notice
 * that resumes the work, never a silent failure: the tap opens the question at once, or queues the work again at once when the
 * network already has the OK.
 */
class HttpOkQuestionTest {

    @After
    fun clear() {
        HttpOkQuestion.take()
    }

    @Test
    fun `a tap asks at once when this network has no OK`() {
        assertEquals(HttpOkQuestion.OnTap.ASK, HttpOkQuestion.onTap(Status.Ask("192.168.1.5", isPrivate = true, networkKey = "wifi-h:7", origin = "192.168.1.5:80")))
    }

    @Test
    fun `a tap on a network that already has the OK queues the work again at once`() {
        assertEquals(HttpOkQuestion.OnTap.QUEUE_AGAIN, HttpOkQuestion.onTap(Status.Allowed))
        assertEquals(HttpOkQuestion.OnTap.QUEUE_AGAIN, HttpOkQuestion.onTap(Status.NoQuestion))
    }

    @Test
    fun `a tap for an address nothing can be sent to queues nothing`() {
        assertEquals(HttpOkQuestion.OnTap.NOTHING, HttpOkQuestion.onTap(Status.Refused))
        assertEquals(HttpOkQuestion.OnTap.NOTHING, HttpOkQuestion.onTap(Status.Unresolved))
    }

    @Test
    fun `the request is taken once`() {
        HttpOkQuestion.request()

        assertTrue(HttpOkQuestion.take())
        assertFalse(HttpOkQuestion.take())
    }

    @Test
    fun `the custom server's rows open the question from the notice, and the OK queues the work again`() {
        val details = SourceBlock.after("ui/screens/SettingsTranscriptionServiceRows.kt", Regex("""private fun CloudServiceDetails\("""))

        assertTrue("the rows do not take the notice's request", details.contains("HttpOkQuestion.take()"))
        assertTrue("a tap does not open the question", details.contains("HttpOkQuestion.OnTap.ASK -> httpAsk ="))
        assertTrue("a tap on an allowed network does not queue again", details.contains("HttpOkQuestion.OnTap.QUEUE_AGAIN -> withContext(Dispatchers.IO) { HttpOkRequeue.afterOk(context) }"))
        assertTrue("Send anyway does not queue again", details.contains("HttpOkRequeue.afterOk(context)\n"))
    }

    @Test
    fun `the router opens Settings at the custom server for the notice`() {
        val router = SourceBlock.file("AppNavigationScreen.kt")

        assertTrue(router.contains("notificationDestination == NotificationDestination.HttpOk) HttpOkQuestion.request()"))
        assertTrue(router.contains("if (httpOkWanted) openSettingsGroup(SettingsGroup.TRANSCRIPTION_AND_SUMMARIES)"))
    }
}
