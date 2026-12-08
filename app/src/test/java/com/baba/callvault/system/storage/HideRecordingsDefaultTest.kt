/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.system.storage

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.storage.HideRecordingsDefault.Install
import com.baba.callvault.system.storage.HideRecordingsDefault.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Security review 2.5.2, E1 (owner decision 2026-12-08): ON for new installs; existing installs unchanged plus one suggestion card. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HideRecordingsDefaultTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(app)

    @Test
    fun `a fresh install gets hide recordings ON and no card`() {
        assertEquals(Outcome.ON_FOR_NEW_INSTALL, HideRecordingsDefault.settle(app) { Install.FRESH })

        assertTrue(prefs.isHideRecordingsEnabled())
        assertFalse(HideRecordingsDefault.suggestionShown(app))
    }

    @Test
    fun `an update with no stored value stays OFF and the card is shown once`() {
        assertEquals(Outcome.UNCHANGED, HideRecordingsDefault.settle(app) { Install.EXISTING })

        assertFalse(prefs.isHideRecordingsEnabled())
        assertTrue("the card is offered", HideRecordingsDefault.suggestionShown(app))
        HideRecordingsDefault.decline(app)
        assertFalse("Not now ends it", HideRecordingsDefault.suggestionShown(app))
        assertEquals("never decided again", Outcome.ALREADY_SETTLED, HideRecordingsDefault.settle(app) { Install.EXISTING })
        assertFalse("and never shown again", HideRecordingsDefault.suggestionShown(app))
        assertFalse(prefs.isHideRecordingsEnabled())
    }

    @Test
    fun `Turn on uses the setting and ends the card`() {
        HideRecordingsDefault.settle(app) { Install.EXISTING }

        HideRecordingsDefault.accept(app)

        assertTrue(prefs.isHideRecordingsEnabled())
        assertFalse(HideRecordingsDefault.suggestionShown(app))
    }

    @Test
    fun `a stored value is never touched, whatever the install looks like`() {
        prefs.setHideRecordingsEnabled(false)
        HideRecordingsDefault.settle(app) { Install.FRESH }
        assertFalse("a stored OFF stays OFF", prefs.isHideRecordingsEnabled())
    }

    @Test
    fun `a stored ON stays ON and needs no card`() {
        prefs.setHideRecordingsEnabled(true)
        HideRecordingsDefault.settle(app) { Install.EXISTING }
        assertTrue(prefs.isHideRecordingsEnabled())
        assertFalse(HideRecordingsDefault.suggestionShown(app))
    }

    @Test
    fun `the card goes when the setting was turned on in Settings meanwhile`() {
        HideRecordingsDefault.settle(app) { Install.EXISTING }
        prefs.setHideRecordingsEnabled(true)
        assertFalse(HideRecordingsDefault.suggestionShown(app))
    }

    @Test
    fun `a fresh install needs positive evidence, anything unread is an existing install`() {
        assertEquals(Install.FRESH, HideRecordingsDefault.installOf(1_000L, 1_000L, setupDone = false))
        assertEquals("updated since install", Install.EXISTING, HideRecordingsDefault.installOf(1_000L, 2_000L, setupDone = false))
        assertEquals("setup already finished", Install.EXISTING, HideRecordingsDefault.installOf(1_000L, 1_000L, setupDone = true))
        assertEquals("unreadable", Install.EXISTING, HideRecordingsDefault.installOf(null, null, setupDone = false))
    }

    private fun alwaysOn(): String = com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(app).orEmpty()

    @Test
    fun `settle writes one always-on line per outcome, with no personal data`() {
        HideRecordingsDefault.settle(app) { Install.FRESH }
        val log = alwaysOn()
        assertTrue(log, log.contains("hide recordings default: ON_FOR_NEW_INSTALL (NEW_INSTALL)"))
    }

    @Test
    fun `an existing install and a stored value are told apart in the line`() {
        HideRecordingsDefault.settle(app) { Install.EXISTING }
        assertTrue(alwaysOn(), alwaysOn().contains("hide recordings default: UNCHANGED (EXISTING_INSTALL)"))
    }

    @Test
    fun `a stored value is named as the reason`() {
        prefs.setHideRecordingsEnabled(false)
        HideRecordingsDefault.settle(app) { Install.FRESH }
        assertTrue(alwaysOn(), alwaysOn().contains("hide recordings default: UNCHANGED (VALUE_STORED)"))
    }

    @Test
    fun `the card answers are each one always-on line`() {
        HideRecordingsDefault.settle(app) { Install.EXISTING }
        HideRecordingsDefault.accept(app)
        assertTrue(alwaysOn(), alwaysOn().contains("hide recordings card: TURN_ON"))
        HideRecordingsDefault.decline(app)
        assertTrue(alwaysOn(), alwaysOn().contains("hide recordings card: NOT_NOW"))
    }
}
