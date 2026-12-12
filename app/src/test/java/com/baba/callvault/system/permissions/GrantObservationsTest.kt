/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.permissions

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.system.permissions.GrantObservations.Body
import com.baba.callvault.system.permissions.GrantObservations.Slot
import com.baba.callvault.system.permissions.GrantObservations.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G08-D (design W3-G08 §5.1): "An update removed a permission" is said only when an observation of the grant, tied to the install,
 * saw it held before this install and not held under it. Every other case is the neutral sentence, which is true.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GrantObservationsTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun fresh() {
        GrantObservations.forgetForTest()
        app.getSharedPreferences("cv_grant_obs", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun `the first look keeps only a current slot`() {
        assertEquals(State(null, Slot(1, true)), GrantObservations.next(State(), 1, true))
    }

    @Test fun `a look under the same install updates held and keeps previous`() {
        val before = State(Slot(1, true), Slot(2, true))
        assertEquals(State(Slot(1, true), Slot(2, true)), GrantObservations.next(before, 2, true))
        val healed = State(Slot(1, true), Slot(2, false))
        assertEquals("a re-grant under this install is held again", State(Slot(1, true), Slot(2, true)), GrantObservations.next(healed, 2, true))
    }

    @Test fun `a new install moves current to previous`() {
        assertEquals(State(Slot(1, true), Slot(2, false)), GrantObservations.next(State(null, Slot(1, true)), 2, false))
    }

    @Test fun `a loss seen inside one install is not an update's loss`() {
        val before = State(Slot(1, true), Slot(2, true))
        val after = GrantObservations.next(before, 2, false)
        assertNull("the earlier install no longer explains it", after.previous)
        assertFalse(GrantObservations.lostByUpdate(after, 2))
    }

    @Test fun `lost by update only when previous held and this install does not hold it`() {
        assertTrue(GrantObservations.lostByUpdate(State(Slot(1, true), Slot(2, false)), 2))
        assertFalse("still held", GrantObservations.lostByUpdate(State(Slot(1, true), Slot(2, true)), 2))
        assertFalse("previous was not held either", GrantObservations.lostByUpdate(State(Slot(1, false), Slot(2, false)), 2))
        assertFalse("no previous (an update from before the observation existed)", GrantObservations.lostByUpdate(State(null, Slot(2, false)), 2))
        assertFalse("nothing seen under this install", GrantObservations.lostByUpdate(State(Slot(1, true), Slot(2, false)), 3))
        assertFalse("nothing at all", GrantObservations.lostByUpdate(State(), 2))
    }

    @Test fun `the card words by the table`() {
        assertEquals("the phone's switch wins", Body.OEM_SWITCH, GrantObservations.body(shellBlocked = true, lostByUpdate = true))
        assertEquals(Body.OEM_SWITCH, GrantObservations.body(shellBlocked = true, lostByUpdate = false))
        assertEquals(Body.UPDATE_REMOVED, GrantObservations.body(shellBlocked = false, lostByUpdate = true))
        assertEquals(Body.NEUTRAL, GrantObservations.body(shellBlocked = false, lostByUpdate = false))
        assertEquals("unreadable is neutral", Body.NEUTRAL, GrantObservations.body(shellBlocked = false, lostByUpdate = null))
    }

    @Test fun `observe writes through the store and the install key reads back`() {
        // Robolectric reports no write-secure-settings grant, so the observed install is "not held".
        val prefs = app.getSharedPreferences("cv_grant_obs", android.content.Context.MODE_PRIVATE)
        prefs.edit().putLong("c_key", 1L).putBoolean("c_held", true).commit()
        GrantObservations.observe(app)
        assertTrue("this install's own key was written", prefs.getLong("c_key", 1L) != 1L)
        assertEquals("the old current became previous", 1L, prefs.getLong("p_key", -1L))
        assertTrue(prefs.getBoolean("p_held", false))
        assertFalse(prefs.getBoolean("c_held", true))
        assertTrue(GrantObservations.lostByThisUpdate(app))
    }

    @Test fun `with nothing observed no update is blamed`() {
        assertFalse(GrantObservations.lostByThisUpdate(app))
    }
}
