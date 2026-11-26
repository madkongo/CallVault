/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G04-A round 3 (BabApps #434, N3): the question counts as asked only after it was posted. A failed post is retried and said in the log. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WdAskingTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val original = WdAsking.poster

    @After
    fun tearDown() { WdAsking.poster = original }

    @Test
    fun `a failed post is not marked as asked, is said in the log, and is tried again`() {
        val ledger = WdLedger.of(app).apply { setWish(UserWdWish.ASKING, "an unknown off") }
        var posts = 0
        WdAsking.poster = { _, _ -> posts++; false }
        assertFalse(WdAsking.askOnce(app, ledger, nobodyKnows = true))
        assertFalse("nothing was put to the user", ledger.askedForCurrent)
        assertFalse(ledger.askedWithin(WdAsking.RATE_LIMIT_MS))
        assertTrue(UsbDebuggingEvents.readForReport(app).orEmpty().contains("could not be posted"))
        WdAsking.poster = { _, _ -> posts++; true }
        assertTrue("the next try posts it", WdAsking.askOnce(app, ledger, nobodyKnows = true))
        assertTrue(ledger.askedForCurrent)
        assertEquals(2, posts)
    }

    @Test
    fun `a thrown post is a failed post`() {
        val ledger = WdLedger.of(app).apply { setWish(UserWdWish.ASKING, "an unknown off") }
        WdAsking.poster = { _, _ -> error("blocked") }
        assertFalse(WdAsking.askOnce(app, ledger, nobodyKnows = true))
        assertFalse(ledger.askedForCurrent)
    }

    @Test
    fun `a question already posted is not posted again`() {
        val ledger = WdLedger.of(app).apply { setWish(UserWdWish.ASKING, "an unknown off") }
        var posts = 0
        WdAsking.poster = { _, _ -> posts++; true }
        WdAsking.askOnce(app, ledger, nobodyKnows = true)
        assertFalse(WdAsking.askOnce(app, ledger, nobodyKnows = true))
        assertEquals(1, posts)
    }

    @Test
    fun `a post that keeps failing is said once per question, not at every retry`() {
        val ledger = WdLedger.of(app).apply { setWish(UserWdWish.ASKING, "an unknown off") }
        WdAsking.poster = { _, _ -> false }
        repeat(4) { WdAsking.askOnce(app, ledger, nobodyKnows = true) }
        val said = UsbDebuggingEvents.readForReport(app).orEmpty().lines().count { it.contains("could not be posted") }
        assertEquals(1, said)
    }
}
