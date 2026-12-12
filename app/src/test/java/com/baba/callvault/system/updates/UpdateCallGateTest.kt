/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.testing.SharedStateReset
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** W3-G17 2.2 (Q31): the updater's call gate, the truth table and what an unreadable gate does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpdateCallGateTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @After fun reset() = SharedStateReset.resetAll()

    @Test fun `the narrow gate free and no activity is free`() =
        assertEquals(UpdateCallGate.Verdict.FREE, UpdateCallGate.decide(narrowFree = true, activityActive = false))

    @Test fun `the narrow gate free but Telecom in a call is a call`() =
        assertEquals(UpdateCallGate.Verdict.UP, UpdateCallGate.decide(narrowFree = true, activityActive = true))

    @Test fun `the narrow gate busy is a call whatever the activity says`() {
        assertEquals(UpdateCallGate.Verdict.UP, UpdateCallGate.decide(narrowFree = false, activityActive = false))
        assertEquals(UpdateCallGate.Verdict.UP, UpdateCallGate.decide(narrowFree = false, activityActive = true))
    }

    @Test fun `a read that throws is unknown and unknown does not let an install go on`() {
        UpdateCallGate.readerOverride = { error("binder died") }
        assertEquals(UpdateCallGate.Verdict.UNKNOWN, UpdateCallGate.read(context))
        assertFalse(UpdateCallGate.callFree(context))
    }

    @Test fun `only FREE lets an install go on`() {
        UpdateCallGate.readerOverride = { UpdateCallGate.Verdict.FREE }
        assertTrue(UpdateCallGate.callFree(context))
        UpdateCallGate.readerOverride = { UpdateCallGate.Verdict.UP }
        assertFalse(UpdateCallGate.callFree(context))
    }

    @Test fun `a read that never returns is unknown after its cap, not a hang`() {
        UpdateCallGate.readerOverride = { Thread.sleep(60_000); UpdateCallGate.Verdict.FREE }
        assertEquals(UpdateCallGate.Verdict.UNKNOWN, UpdateCallGate.readBounded(context, BoundedName.UPDATE_CONFIRM, 100))
    }

    @Test fun `a quiet phone reads free through the real gate`() {
        assertEquals(UpdateCallGate.Verdict.FREE, UpdateCallGate.read(context))
    }
}
