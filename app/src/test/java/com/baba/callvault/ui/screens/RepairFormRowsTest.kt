/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import com.baba.callvault.onboarding.OnboardingStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G08-B (design W3-G08 §3.4, N2-132, T10): the repair form lists only what is off, marks Required or Optional, and a first denial stays on screen. */
class RepairFormRowsTest {

    private fun status(
        notifications: Boolean = true, transport: Boolean = true, phone: Boolean = true,
        callLog: Boolean = true, contacts: Boolean = true, battery: Boolean = true, wizard: Boolean = true,
    ) = OnboardingStatus.Status(
        disclaimerAccepted = true, notificationsGranted = notifications, contactsGranted = contacts, phoneStateGranted = phone,
        callLogGranted = callLog, batteryExempted = battery, adbConnected = transport, wizardCompleted = wizard,
    )

    @Test fun `only what is off is listed`() {
        assertEquals(emptyList<RepairRow>(), PermissionsRepairRows.rows(status()))
        assertEquals(listOf(RepairItem.CALL_LOG), PermissionsRepairRows.rows(status(callLog = false)).map { it.item })
    }

    @Test fun `phone and pairing are required and the rest optional`() {
        val all = PermissionsRepairRows.rows(status(notifications = false, transport = false, phone = false, callLog = false, contacts = false, battery = false))
        assertEquals(
            mapOf(
                RepairItem.NOTIFICATIONS to false, RepairItem.TRANSPORT to true, RepairItem.PHONE to true,
                RepairItem.CALL_LOG to false, RepairItem.CONTACTS to false, RepairItem.BATTERY to false,
            ),
            all.associate { it.item to it.required },
        )
    }

    @Test fun `the button reads Done once nothing required is off`() {
        assertTrue(PermissionsRepairRows.isDone(status(callLog = false, contacts = false, battery = false, notifications = false)))
        assertFalse(PermissionsRepairRows.isDone(status(phone = false)))
        assertFalse(PermissionsRepairRows.isDone(status(transport = false)))
    }

    @Test fun `the form is the repair form only after setup`() {
        assertTrue(PermissionsRepairRows.isRepair(status()))
        assertFalse(PermissionsRepairRows.isRepair(status(wizard = false)))
    }

    @Test fun `a first denial stays on screen, a blocked or unknown one opens App info`() {
        assertFalse(PermissionDenialPolicy.opensAppInfo(granted = true, rationale = false))
        assertFalse(PermissionDenialPolicy.opensAppInfo(granted = false, rationale = true))
        assertTrue(PermissionDenialPolicy.opensAppInfo(granted = false, rationale = false))
        assertTrue(PermissionDenialPolicy.opensAppInfo(granted = false, rationale = null))
    }

    @Test fun `with only an optional item off the big button still asks for it`() {
        val onlyCallLog = status(callLog = false)
        assertFalse(PermissionsRepairRows.primaryIsDone(onlyCallLog))
        assertTrue(PermissionsRepairRows.showsLeaveButton(onlyCallLog))
    }

    @Test fun `with a required item off the big button asks and there is no second Done`() {
        val phoneOff = status(phone = false, callLog = false)
        assertFalse(PermissionsRepairRows.primaryIsDone(phoneOff))
        assertFalse(PermissionsRepairRows.showsLeaveButton(phoneOff))
    }

    @Test fun `with nothing listed the big button is Done and there is no second one`() {
        assertTrue(PermissionsRepairRows.primaryIsDone(status()))
        assertFalse(PermissionsRepairRows.showsLeaveButton(status()))
    }
}
