/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.integrations.adb.setWish
import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UserWdWish
import com.baba.callvault.integrations.adb.WdLedger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G04-A (BabApps #434): the user's answer is what sets the wish, and the commit is made off the main looper (the receiver holds the broadcast open). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WirelessDebuggingActionReceiverTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    private fun waitFor(condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < end) { if (condition()) return true; Thread.sleep(25) }
        return condition()
    }

    @Test
    fun `"I switched it off" sets the wish to wanting it off`() {
        WdLedger.of(app).setWish(UserWdWish.ASKING, "an unknown off")
        WirelessDebuggingActionReceiver().onReceive(app, Intent("com.baba.callvault.action.KEEP_WIRELESS_DEBUGGING_OFF"))
        assertTrue(waitFor { WdLedger.of(app).wish == UserWdWish.WANTS_OFF })
    }

    @Test
    fun `"turn it back on" sets the wish to wanting it on`() {
        WdLedger.of(app).setWish(UserWdWish.ASKING, "an unknown off")
        WirelessDebuggingActionReceiver().onReceive(app, Intent("com.baba.callvault.action.TURN_WIRELESS_DEBUGGING_ON"))
        assertTrue(waitFor { WdLedger.of(app).wish == UserWdWish.WANTS_ON })
        assertEquals(UserWdWish.WANTS_ON, WdLedger.of(app).wish)
    }

    @Test
    fun `the receiver's ledger write is on its own thread, not on the main looper`() {
        val src = java.io.File("src/main/java/com/baba/callvault/services/recording/WirelessDebuggingActionReceiver.kt").readText()
        val keepOff = src.substringAfter("ACTION_KEEP_OFF) {").substringBefore("return\n")
        assertTrue(keepOff.indexOf("runOffMain(") in 0 until keepOff.indexOf("setWish("))
        assertEquals("one raw thread in the receiver", 1, Regex("""\bThread \{""").findAll(src).count())
    }

    @Test
    fun `the question is taken down only after the answer is stored, and an error in the worker is caught and said`() {
        val src = java.io.File("src/main/java/com/baba/callvault/services/recording/WirelessDebuggingActionReceiver.kt").readText()
        val keepOff = src.substringAfter("ACTION_KEEP_OFF) {").substringBefore("return\n")
        assertTrue(keepOff.indexOf("setWish(") in 0 until keepOff.indexOf("clearWirelessDebuggingQuestion("))
        assertTrue("an exception in the worker is caught", src.contains("catch (t: Throwable)"))
    }
}
