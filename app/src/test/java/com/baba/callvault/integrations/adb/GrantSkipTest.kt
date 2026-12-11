/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.DebugFaults
import com.baba.callvault.testing.SharedStateReset
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * G06-C (N2-062): the self-grant is skipped only when the phone's OWN property says the shell is blocked, and said once per
 * process. Every other phone still tries the grant. The Robolectric half runs the real [AdbShell.grantSecureSettingsIfNeeded]:
 * an attempt leaves the remembered grant state behind (the shell here has no connection, so it ends UNKNOWN), a skip leaves nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GrantSkipTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val skipLine = "Self-grant of WRITE_SECURE_SETTINGS skipped"

    @Before
    fun setUp() {
        AdbShell.forgetGrantSkipForTest()
        ShadowLog.clear()
    }

    @After
    fun tearDown() {
        DebugFaults.readForTest = null
        SharedStateReset.resetAll()
    }

    @Test
    fun `only a blocked property skips`() {
        assertTrue(ShellGrantGate.skipsGrant("true"))
        assertTrue(ShellGrantGate.skipsGrant(" true\n"))
        assertFalse(ShellGrantGate.skipsGrant("false"))
        assertFalse("an absent property is every non-OPPO phone", ShellGrantGate.skipsGrant(null))
        assertFalse(ShellGrantGate.skipsGrant(""))
        assertFalse(ShellGrantGate.skipsGrant("garbage"))
    }

    @Test
    fun `a blocked phone makes no attempt and says so once`() {
        DebugFaults.readForTest = { "grant_blocked" }
        AdbShell.grantSecureSettingsIfNeeded(context)
        AdbShell.grantSecureSettingsIfNeeded(context)
        assertNull("no pm grant ran, so nothing was remembered", AppPreferences(context).getShellGrantState())
        assertEquals(1, ShadowLog.getLogs().count { it.msg.contains(skipLine) })
    }

    @Test
    fun `a phone that does not say blocked still tries the grant`() {
        DebugFaults.readForTest = { "" }
        AdbShell.grantSecureSettingsIfNeeded(context)
        assertEquals("the attempt ran and found nothing", "UNKNOWN", AppPreferences(context).getShellGrantState())
        assertEquals(0, ShadowLog.getLogs().count { it.msg.contains(skipLine) })
    }
}
