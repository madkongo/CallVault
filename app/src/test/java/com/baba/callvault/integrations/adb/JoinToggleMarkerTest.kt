/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps item 143 review H2: the in-flight marker is durable and carries the prior ownership. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class JoinToggleMarkerTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Test
    fun a_marker_survives_a_new_instance_like_a_restarted_process_and_keeps_the_prior_ownership() {
        assertTrue(JoinToggleMarker(app).begin(priorEnabledByUs = true))
        val after = JoinToggleMarker(app)
        assertTrue(after.isPending())
        assertTrue(after.priorEnabledByUs())
        assertTrue(after.clear())
        assertFalse(JoinToggleMarker(app).isPending())
    }

    @Test
    fun `in flight only within the window from the real start, whatever renewals did`() {
        val now = System.currentTimeMillis()
        assertTrue(JoinToggleMarker(app).begin(priorEnabledByUs = false, nowMs = now - 30_000L))
        val m = JoinToggleMarker(app)
        assertFalse(m.inFlight(now))
        assertTrue(m.renew(now)) // renewed: fresh for recovery, but not "in flight" again
        assertFalse(m.inFlight(now))
        assertTrue(m.begin(priorEnabledByUs = false, nowMs = now - 1_000L))
        assertTrue(m.inFlight(now))
        m.clear()
        assertFalse(m.inFlight(now))
    }

    @Test
    fun `a change is noted only after the flight, whether or not it was found unreadable yet, and a new toggle forgets it`() {
        val m = JoinToggleMarker(app)
        assertTrue(m.begin(priorEnabledByUs = true))
        assertFalse("our own toggle's flight", m.noteChangeSeen())
        assertTrue(m.begin(priorEnabledByUs = true, nowMs = System.currentTimeMillis() - 60_000L))
        assertTrue(m.noteChangeSeen())
        assertTrue(m.changeSeen())
        assertFalse(m.isUnreadable())
        assertTrue(m.markUnreadable())
        assertTrue(m.begin(priorEnabledByUs = true))
        assertFalse(m.isUnreadable())
        assertFalse(m.changeSeen())
        m.clear()
        assertFalse("nothing pending", m.noteChangeSeen())
    }

    @Test
    fun `ending the flight makes an off afterwards the user's even though the marker is still pending`() {
        val m = JoinToggleMarker(app)
        assertTrue(m.begin(priorEnabledByUs = false))
        assertTrue(m.inFlight(System.currentTimeMillis()))
        assertTrue(m.endFlight())
        assertFalse(m.inFlight(System.currentTimeMillis()))
        assertTrue(m.isPending())
        m.clear()
    }
}
