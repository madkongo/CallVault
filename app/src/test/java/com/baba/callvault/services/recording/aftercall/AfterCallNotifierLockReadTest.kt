/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.aftercall

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Security review 2.5.2 round 2: an app-lock read that fails counts as locked (the question names nobody) and is logged. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AfterCallNotifierLockReadTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val original = AfterCallNotifier.isAppLockOn

    @After
    fun tearDown() {
        AfterCallNotifier.isAppLockOn = original
    }

    @Test
    fun `a failing lock read hides who, logs it, and still builds the question`() {
        AfterCallNotifier.isAppLockOn = { error("biometric service gone") }
        assertTrue(AfterCallNotifier.hideWho(context))
        val held = AfterCallDecisions.Held("20261106_101500_in_0501234567.ogg", "content://t/x".toUri(), "audio/ogg", 0L, false)
        AfterCallNotifier.prepareQuestion(context, held)
        val log = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(log, log.contains("the app lock could not be read (IllegalStateException)"))
    }
}
