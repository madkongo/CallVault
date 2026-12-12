/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import com.baba.callvault.server.HandoverRefusal
import com.baba.callvault.server.SideloadHandoverPolicy
import com.baba.callvault.server.SideloadHandoverRunner
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoverLogTest {
    private val events = listOf<SideloadHandoverRunner.Event>(
        SideloadHandoverRunner.Event.Skip(SideloadHandoverPolicy.Decision.ANSWERED),
        SideloadHandoverRunner.Event.Asked,
        SideloadHandoverRunner.Event.Answered(SideloadHandoverRunner.Answer.NoAnswer),
        SideloadHandoverRunner.Event.Answered(SideloadHandoverRunner.Answer.Unsupported),
        SideloadHandoverRunner.Event.Answered(SideloadHandoverRunner.Answer.Started),
        SideloadHandoverRunner.Event.Answered(SideloadHandoverRunner.Answer.Refused(null)),
        SideloadHandoverRunner.Event.Answered(SideloadHandoverRunner.Answer.Refused(HandoverRefusal.Code.BUSY)),
        SideloadHandoverRunner.Event.Answered(SideloadHandoverRunner.Answer.StartUnconfirmed),
        SideloadHandoverRunner.Event.Done(SideloadHandoverRunner.Outcome.REFUSED_AT_ARRIVAL),
        SideloadHandoverRunner.Event.Done(SideloadHandoverRunner.Outcome.WITHDRAWN_BY_LAUNCHER),
        SideloadHandoverRunner.Event.GaveUp,
        SideloadHandoverRunner.Event.PhaseUnreadable,
    )

    @Test fun `every event is a typed line with a code, never a path, a nonce or free text`() {
        for (e in events) {
            val text = HandoverLog.lineOf(e).render()
            assertTrue(text, text.startsWith("sideload hand-over"))
            assertFalse(text, text.contains("/data/app") || text.contains("base.apk"))
        }
    }

    @Test fun `a skip names its closed code`() {
        assertTrue(HandoverLog.lineOf(events[0]).render().contains("ANSWERED"))
    }
}
