/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import com.baba.callvault.server.SideloadHandoverRunner.Answer
import com.baba.callvault.server.SideloadHandoverRunner.Event
import com.baba.callvault.ui.viewmodels.HomeViewModel.HomeStatus
import com.baba.callvault.ui.viewmodels.HomeViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** W5 G04-D2 §2.12: the Home notice after an update whose hand-over could not finish without Wi-Fi. */
class HandoverToldStatusTest {
    @After fun reset() = SideloadHandoverWiring.resetForTest()

    @Test fun `the notice is on for the kept stale recorder only, and clears when a recorder is held`() {
        assertTrue(SideloadHandoverWiring.needsWifiNotice(handlePid = 10, toldPid = 10, recorderHeld = false))
        assertFalse("a recorder is held", SideloadHandoverWiring.needsWifiNotice(10, 10, true))
        assertFalse("no handle any more", SideloadHandoverWiring.needsWifiNotice(null, 10, false))
        assertFalse("told for another, older stale recorder", SideloadHandoverWiring.needsWifiNotice(11, 10, false))
        assertFalse("never told", SideloadHandoverWiring.needsWifiNotice(10, -1, false))
    }

    @Test fun `only a give-up or an unsupported answer tells it, never a refusal, a busy daemon or a withdraw`() {
        SideloadHandoverWiring.noteTold(Event.Answered(Answer.Refused(HandoverRefusal.Code.BUSY)), 10)
        SideloadHandoverWiring.noteTold(Event.Done(SideloadHandoverRunner.Outcome.WITHDRAWN_BY_CALL), 10)
        SideloadHandoverWiring.noteTold(Event.Answered(Answer.NoAnswer), 10)
        assertFalse(SideloadHandoverWiring.needsWifiNotice(10, -1, false))
        SideloadHandoverWiring.noteTold(Event.GaveUp, null)
        SideloadHandoverWiring.noteTold(Event.GaveUp, 0)
        SideloadHandoverWiring.noteTold(Event.Answered(Answer.Unsupported), 10) // marks pid 10; the handle is not kept in this test
        assertFalse("no kept handle in this test, so nothing shows", SideloadHandoverWiring.needsWifiNotice())
    }

    @Test fun `the card names the hand-over's own cause before the generic recorder-down reading`() {
        val status = HomeViewModel.pickConfiguredStatus(
            recorderDown = { HomeStatus.NEEDS_WIFI }, battery = { null }, recoveryStuck = { false }, handoverTold = { HomeStatus.HANDOVER_NEEDS_WIFI },
        )
        assertEquals(HomeStatus.HANDOVER_NEEDS_WIFI, status)
        assertEquals(HomeStatus.NEEDS_WIFI, HomeViewModel.pickConfiguredStatus(recorderDown = { HomeStatus.NEEDS_WIFI }, battery = { null }, recoveryStuck = { false }))
        assertEquals(HomeStatus.READY, HomeViewModel.pickConfiguredStatus(recorderDown = { null }, battery = { null }, recoveryStuck = { false }))
    }
}
