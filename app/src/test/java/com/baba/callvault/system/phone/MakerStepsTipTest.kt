/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.phone

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G08-C (design W3-G08 §4.1, M4): the Home tip shows only when a probe resolved a maker screen and the user has said neither "Done" nor
 * "Not now". An unreadable or unwritable answer never makes the tip nag, and is told once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MakerStepsTipTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun fresh() {
        MakerStepsTip.forgetForTest()
        app.getSharedPreferences("cv_maker_steps", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }

    private class FakeStore(var confirmed: Boolean = false, var notNow: Boolean = false, val readFails: Boolean = false, val writeOk: Boolean = true) :
        MakerStepsTip.Store {
        override fun confirmed() = if (readFails) throw IllegalStateException("x") else confirmed
        override fun notNow() = if (readFails) throw IllegalStateException("x") else notNow
        override fun writeConfirmed() = writeOk.also { if (it) confirmed = true }
        override fun writeNotNow() = writeOk.also { if (it) notNow = true }
    }

    @Test fun `the tip shows only for a resolved screen with no answer yet`() {
        assertTrue(MakerStepsTip.shouldShow(true, FakeStore()))
        assertFalse("no screen resolved on this phone: the row only", MakerStepsTip.shouldShow(false, FakeStore()))
        assertFalse("Done", MakerStepsTip.shouldShow(true, FakeStore(confirmed = true)))
        assertFalse("Not now", MakerStepsTip.shouldShow(true, FakeStore(notNow = true)))
    }

    @Test fun `an unreadable answer shows no tip, rather than nagging`() {
        assertFalse(MakerStepsTip.shouldShow(true, FakeStore(readFails = true)))
        assertFalse(MakerStepsTip.shouldShow(true, null))
    }

    @Test fun `an unreadable answer is told once per process`() {
        val before = UsbDebuggingEvents.readForReport(app).orEmpty().split("maker steps:").size
        MakerStepsTip.shouldShow(true, FakeStore(readFails = true), app)
        MakerStepsTip.shouldShow(true, FakeStore(readFails = true), app)
        val log = UsbDebuggingEvents.readForReport(app).orEmpty()
        assertEquals(before + 1, log.split("maker steps:").size)
        assertTrue(log, log.contains("maker steps: the tip answer could not be read"))
    }

    @Test fun `Done and Not now are kept on this install and independent of each other`() {
        assertTrue(MakerStepsTip.shouldShow(app, true))
        assertTrue(MakerStepsTip.notNow(app))
        assertFalse(MakerStepsTip.shouldShow(app, true))
        MakerStepsTip.forgetForTest()
        app.getSharedPreferences("cv_maker_steps", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        assertTrue(MakerStepsTip.confirm(app))
        assertFalse(MakerStepsTip.shouldShow(app, true))
    }

    @Test fun `a write that failed reports false and is told, so the tip is shown again next time`() {
        val store = FakeStore(writeOk = false)
        assertFalse(MakerStepsTip.confirm(store, app))
        assertFalse(MakerStepsTip.notNow(store, app))
        assertTrue(MakerStepsTip.shouldShow(true, store))
        assertTrue(UsbDebuggingEvents.readForReport(app).orEmpty().contains("maker steps: the tip answer could not be saved"))
    }
}
