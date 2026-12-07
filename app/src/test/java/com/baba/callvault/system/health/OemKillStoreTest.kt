/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #533: what the phone-kill notice keeps between starts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OemKillStoreTest {

    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test
    fun `a fresh install has every mark at never`() {
        assertEquals(OemKillNotice.State(), OemKillStore.load(context))
        assertEquals(0L, OemKillStore.loggedKillAt(context))
    }

    @Test
    fun `each mark is kept and tapping the screen button restarts the held check`() {
        assertTrue(OemKillStore.dismiss(context, 100L))
        assertTrue(OemKillStore.markNotified(context, 200L))
        assertTrue(OemKillStore.markHeld(context, 300L))
        assertEquals(OemKillNotice.State(cardDismissedAt = 100L, lastNotifiedAt = 200L, heldSince = 300L), OemKillStore.load(context))
        assertTrue(OemKillStore.markScreenOpened(context, 400L))
        assertEquals("a new tap ends a held spell", OemKillNotice.State(cardDismissedAt = 100L, lastNotifiedAt = 200L, screenOpenedAt = 400L), OemKillStore.load(context))
        assertTrue(OemKillStore.markHeld(context, 500L))
        assertTrue("one edit: the tap clears the held mark in the same commit as it writes the screen mark", OemKillStore.markScreenOpened(context, 600L))
        assertEquals(0L, OemKillStore.load(context).heldSince)
        assertEquals(600L, OemKillStore.load(context).screenOpenedAt)
        assertTrue(OemKillStore.markLogged(context, 55L))
        assertEquals(55L, OemKillStore.loggedKillAt(context))
    }
}
