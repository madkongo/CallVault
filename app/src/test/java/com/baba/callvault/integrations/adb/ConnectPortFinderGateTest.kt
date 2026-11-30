/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.integrations.adb

import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.services.recording.WdChangeHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N2-123 (BabApps G04-C): the failed-port-search gate was reset by every own-write MARK, so a write that never happened (ALREADY_SET,
 * refused) reopened a 5 s scan each time. Now only a confirmed change resets it: a value the observer read that differs from the last
 * one, or a write that came back written.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConnectPortFinderGateTest {

    private fun resets(block: () -> Unit): Int {
        val before = ConnectPortFinder.gateResets.get()
        block()
        return ConnectPortFinder.gateResets.get() - before
    }

    private fun attach() {
        WdLedger.attach(ApplicationProvider.getApplicationContext<android.app.Application>())
    }

    @Test
    fun `a mark made before a write resets nothing`() {
        attach()
        assertEquals(0, resets { AdbShell.markOwnWirelessDebuggingWrite(1) })
        assertEquals(0, resets { AdbShell.markOwnWirelessDebuggingWritePending(1) })
    }

    @Test
    fun `a write that did not happen resets nothing`() {
        attach()
        AdbShell.markOwnWirelessDebuggingWritePending(1)
        assertEquals(0, resets { AdbShell.unmarkOwnWirelessDebuggingWrite(1) })
    }

    @Test
    fun `a write that came back written resets the gate`() {
        attach()
        AdbShell.markOwnWirelessDebuggingWritePending(0)
        assertEquals(1, resets { AdbShell.confirmOwnWirelessDebuggingWrite(0) })
    }

    @Test
    fun `an enable that was really written resets the gate`() {
        attach()
        val context = ApplicationProvider.getApplicationContext<android.app.Application>()
        assertEquals(1, resets { AdbShell.recordOurEnable(context, com.baba.callvault.data.AppPreferences(context), borrowing = false) })
    }

    @Test
    fun `the observer resets only on a value that differs from the last one read`() {
        assertTrue("first read in this process", WdChangeHandler.resetsPortSearch(previouslySeenOn = null, nowOn = true))
        assertTrue(WdChangeHandler.resetsPortSearch(previouslySeenOn = false, nowOn = true))
        assertTrue(WdChangeHandler.resetsPortSearch(previouslySeenOn = true, nowOn = false))
        assertFalse("the same on seen twice", WdChangeHandler.resetsPortSearch(previouslySeenOn = true, nowOn = true))
        assertFalse("the same off seen twice", WdChangeHandler.resetsPortSearch(previouslySeenOn = false, nowOn = false))
    }
}
