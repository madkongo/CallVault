/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoBlockerPolicyTest {

    private val recent = 60_000L

    @Test fun `key reading 1 confirms it with or without a symptom or the package`() {
        assertEquals(AutoBlockerVerdict.CONFIRMED, AutoBlockerPolicy.decide(AutoBlockerKeyRead.ON, false, null))
        assertEquals(AutoBlockerVerdict.CONFIRMED, AutoBlockerPolicy.decide(AutoBlockerKeyRead.ON, true, recent))
    }

    @Test fun `key reading 0 never blocks, whatever the symptom`() {
        assertEquals(AutoBlockerVerdict.NOT_BLOCKING, AutoBlockerPolicy.decide(AutoBlockerKeyRead.OFF, true, recent))
        assertFalse(AutoBlockerPolicy.decide(AutoBlockerKeyRead.OFF, true, recent).blocking)
    }

    @Test fun `a symptom alone does not claim Auto Blocker on a phone without its package`() {
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlockerPolicy.decide(AutoBlockerKeyRead.UNREADABLE, false, recent))
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlockerPolicy.decide(AutoBlockerKeyRead.ABSENT, false, recent))
    }

    @Test fun `an unreadable key with the package and a recent symptom is inferred`() {
        val v = AutoBlockerPolicy.decide(AutoBlockerKeyRead.UNREADABLE, true, recent)
        assertEquals(AutoBlockerVerdict.INFERRED, v)
        assertTrue(v.blocking)
    }

    @Test fun `an unreadable key with the package but no symptom says nothing`() {
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlockerPolicy.decide(AutoBlockerKeyRead.UNREADABLE, true, null))
    }

    @Test fun `the inferred verdict ends after the hold so the loop is tried again`() {
        assertEquals(AutoBlockerVerdict.INFERRED, AutoBlockerPolicy.decide(AutoBlockerKeyRead.UNREADABLE, true, AutoBlockerPolicy.INFER_HOLD_MS - 1))
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlockerPolicy.decide(AutoBlockerKeyRead.UNREADABLE, true, AutoBlockerPolicy.INFER_HOLD_MS))
    }

    @Test fun `a symptom stamped in the future (clock moved back) is not trusted`() {
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlockerPolicy.decide(AutoBlockerKeyRead.UNREADABLE, true, -5_000L))
    }

    @Test fun `an absent key on a phone with the package is plainly not blocking`() {
        assertEquals(AutoBlockerVerdict.NOT_BLOCKING, AutoBlockerPolicy.decide(AutoBlockerKeyRead.ABSENT, true, recent))
    }
}
