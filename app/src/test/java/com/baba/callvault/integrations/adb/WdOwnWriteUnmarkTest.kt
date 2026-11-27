/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G04-A (BabApps #434, N2-038): the no-argument unmark dropped BOTH values' marks, so a failed ON write also forgot our own OFF that the
 * observer had not yet read, and that late OFF was taken as the user's. Every caller now names the value it marked, and the compiler is the guard.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WdOwnWriteUnmarkTest {
    private fun adbSource(name: String): String =
        File("src/main/java/com/baba/callvault/integrations/adb/$name").readText()

    @Test
    fun `there is no unmark that forgets every value`() {
        val shell = adbSource("AdbShell.kt")
        assertFalse(shell.contains("fun unmarkOwnWirelessDebuggingWrite()"))
        assertFalse("no caller may unmark without naming the value", Regex("""unmarkOwnWirelessDebuggingWrite\(\s*\)""").containsMatchIn(shell + adbSource("ShutdownWdHook.kt")))
    }

    @Test
    fun `unmarkAll is only used to reset the ledger for a new boot`() {
        val users = File("src/main/java/com/baba/callvault").walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }
            .filter { it.readText().contains("unmarkAll(") }.map { it.name }.toSet()
        assertTrue(users.toString(), users == setOf("OwnWriteMarks.kt", "WdLedger.kt"))
    }

    @Test
    fun `a failed on write keeps the off we wrote a moment ago, through the real AdbShell marks`() {
        val context = ApplicationProvider.getApplicationContext<android.app.Application>()
        WdLedger.attach(context)
        AdbShell.markOwnWirelessDebuggingWrite(0)          // our own off, not yet read by the observer
        AdbShell.markOwnWirelessDebuggingWritePending(1)   // an on we are about to write
        AdbShell.unmarkOwnWirelessDebuggingWrite(1)        // the on never happened
        assertTrue("the late off is still ours", AdbShell.didWeJustSetWirelessDebugging(enabled = false))
        assertFalse(AdbShell.didWeJustSetWirelessDebugging(enabled = true))
    }
}
