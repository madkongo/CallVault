/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.onboarding

import com.baba.callvault.resolveScreen
import com.baba.callvault.ui.navigation.AppScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G08-B (design W3-G08 §3.1, N2-075): after setup finished, only the transport sends the user back to the setup list.
 * Asked through the router's own [resolveScreen] and the share target's [OnboardingStatus.Status.isAppSetUp], so a guard that nothing calls cannot pass.
 */
class RouteAfterSetupTest {

    private fun status(
        disclaimer: Boolean = true,
        wizard: Boolean = true,
        transport: Boolean = true,
        notifications: Boolean = true,
        contacts: Boolean = true,
        phone: Boolean = true,
        callLog: Boolean = true,
        battery: Boolean = true,
    ) = OnboardingStatus.Status(
        disclaimerAccepted = disclaimer,
        notificationsGranted = notifications,
        contactsGranted = contacts,
        phoneStateGranted = phone,
        callLogGranted = callLog,
        batteryExempted = battery,
        adbConnected = transport,
        wizardCompleted = wizard,
    )

    @Test fun `a revoked permission after setup opens Home`() {
        for (s in listOf(
            status(phone = false), status(callLog = false), status(contacts = false),
            status(notifications = false), status(battery = false),
            status(phone = false, callLog = false, contacts = false, notifications = false, battery = false),
        )) {
            assertEquals(AppScreen.Home, resolveScreen(s))
            assertTrue(s.isAppSetUp())
        }
    }

    @Test fun `a lost pairing after setup still opens the repair form`() {
        assertEquals(AppScreen.Permissions, resolveScreen(status(transport = false)))
        assertFalse(status(transport = false).isAppSetUp())
    }

    @Test fun `first setup is unchanged`() {
        assertEquals(AppScreen.Disclaimer, resolveScreen(status(disclaimer = false)))
        assertEquals(AppScreen.Permissions, resolveScreen(status(wizard = false, phone = false)))
        assertEquals(AppScreen.Permissions, resolveScreen(status(wizard = false, transport = false)))
        assertEquals(AppScreen.Wizard, resolveScreen(status(wizard = false)))
        assertFalse(status(wizard = false).isAppSetUp())
    }

    @Test fun `the disclaimer outranks everything`() {
        assertEquals(AppScreen.Disclaimer, resolveScreen(status(disclaimer = false, phone = false, transport = false)))
        assertFalse(status(disclaimer = false).isAppSetUp())
    }

    @Test fun `a set up app with everything granted opens Home`() {
        assertEquals(AppScreen.Home, resolveScreen(status()))
        assertTrue(status().isAppSetUp())
    }
}
