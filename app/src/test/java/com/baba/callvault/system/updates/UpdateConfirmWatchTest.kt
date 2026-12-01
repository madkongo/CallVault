/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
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

/** W3-G17 14.4 (N4): the call-start listener lives only while one confirm is outstanding, and a real call abandons that session. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpdateConfirmWatchTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private var registered = 0
    private var released = 0
    private val abandoned = mutableListOf<Int>()
    private var verdict = UpdateCallGate.Verdict.UP

    @Before fun setUp() {
        UpdateConfirmWatch.registrar = UpdateConfirmWatch.Registrar { _, _ -> registered++; UpdateConfirmWatch.Handle { released++ } }
        UpdateConfirmWatch.verifier = { verdict }
        UpdateConfirmWatch.abandoner = { _, id -> abandoned += id; true }
        AppPreferences(app).setPendingUpdateTag("v9.9.9")
    }

    @After fun tearDown() = SharedStateReset.resetAll()

    @Test fun `nothing is registered until a confirm is outstanding`() {
        assertEquals(0, registered)
        assertNull(UpdateConfirmWatch.armedSessionForTest())
    }

    @Test fun `arming registers one listener and disarming releases it`() {
        UpdateConfirmWatch.arm(app, 7)
        assertEquals(1, registered)
        assertEquals(7, UpdateConfirmWatch.armedSessionForTest())
        UpdateConfirmWatch.disarm()
        assertEquals(1, released)
        assertNull(UpdateConfirmWatch.armedSessionForTest())
    }

    @Test fun `a call that starts abandons the session, releases the listener and owes the ready notice`() {
        UpdateConfirmWatch.arm(app, 7)
        UpdateConfirmWatch.onSignal(app)
        assertEquals(listOf(7), abandoned)
        assertEquals(1, released)
        assertTrue(UpdateConfirmWatch.wasAbandonedForCall(7))
        assertNull(AppPreferences(app).getPendingUpdateTag())
        assertTrue(AppPreferences(app).isUpdateReadyPending())
    }

    @Test fun `a signal that is not a call leaves the confirm alone`() {
        verdict = UpdateCallGate.Verdict.FREE
        UpdateConfirmWatch.arm(app, 7)
        UpdateConfirmWatch.onSignal(app)
        assertTrue(abandoned.isEmpty())
        assertEquals(7, UpdateConfirmWatch.armedSessionForTest())
        assertFalse(UpdateConfirmWatch.wasAbandonedForCall(7))
    }

    @Test fun `a signal after the watch ended abandons nothing`() {
        UpdateConfirmWatch.arm(app, 7)
        UpdateConfirmWatch.disarm()
        UpdateConfirmWatch.onSignal(app)
        assertTrue(abandoned.isEmpty())
    }

    @Test fun `the 30 minute bound releases only the session it was set for`() {
        UpdateConfirmWatch.arm(app, 7)
        UpdateConfirmWatch.disarmIf(8)
        assertEquals(7, UpdateConfirmWatch.armedSessionForTest())
        UpdateConfirmWatch.disarmIf(7)
        assertNull(UpdateConfirmWatch.armedSessionForTest())
        assertEquals(1, released)
    }

    @Test fun `arming a second session ends the first watch`() {
        UpdateConfirmWatch.arm(app, 7)
        UpdateConfirmWatch.arm(app, 9)
        assertEquals(1, released)
        assertEquals(9, UpdateConfirmWatch.armedSessionForTest())
    }

    @Test fun `a registration that throws leaves the host-side spare and does not crash`() {
        UpdateConfirmWatch.registrar = UpdateConfirmWatch.Registrar { _, _ -> throw SecurityException("no phone permission") }
        UpdateConfirmWatch.arm(app, 7)
        UpdateConfirmWatch.disarm()
    }
}
