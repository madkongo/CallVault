/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.voip

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G03-A §2.6 (M4, L5): a phone whose capture owner is never readable is told once, only when it matters. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IdentityReadabilityTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before fun clear() { app.getSharedPreferences(IdentityReadability.PREFS, 0).edit().clear().commit() }

    @Test fun `three unreadable calls in a row cross once`() {
        assertEquals(IdentityReadability.Note(1, false), IdentityReadability.note(app, true))
        assertEquals(IdentityReadability.Note(2, false), IdentityReadability.note(app, true))
        assertEquals(IdentityReadability.Note(3, true), IdentityReadability.note(app, true))
        assertEquals(IdentityReadability.Note(4, false), IdentityReadability.note(app, true))
    }

    @Test fun `the row shows only when an app is switched off`() {
        repeat(3) { IdentityReadability.note(app, true) }
        assertTrue(IdentityReadability.shouldShowRow(app, anyAppSwitchedOff = true))
        assertFalse(IdentityReadability.shouldShowRow(app, anyAppSwitchedOff = false))
    }

    @Test fun `the first readable call resets the streak and the row`() {
        repeat(3) { IdentityReadability.note(app, true) }
        assertEquals(IdentityReadability.Note(0, false), IdentityReadability.note(app, false))
        assertFalse(IdentityReadability.shouldShowRow(app, true))
    }

    @Test fun `dismissed, the row stays away until a reset and a new streak`() {
        repeat(3) { IdentityReadability.note(app, true) }
        IdentityReadability.dismiss(app)
        assertFalse(IdentityReadability.shouldShowRow(app, true))
        IdentityReadability.note(app, true)
        assertFalse(IdentityReadability.shouldShowRow(app, true))
        IdentityReadability.note(app, false)
        repeat(3) { IdentityReadability.note(app, true) }
        assertTrue(IdentityReadability.shouldShowRow(app, true))
    }

    @Test fun `per package - three calls of a switched-off app whose skip the unreadable mode blocked show the row`() {
        repeat(2) { IdentityReadability.notePackage(app, "com.microsoft.teams", blocked = true) }
        assertFalse(IdentityReadability.shouldShowRow(app, true))
        IdentityReadability.notePackage(app, "com.microsoft.teams", blocked = true)
        assertTrue(IdentityReadability.shouldShowRow(app, true))
        assertFalse(IdentityReadability.shouldShowRow(app, false))
    }

    @Test fun `per package - any readable call resets it`() {
        repeat(3) { IdentityReadability.notePackage(app, "com.microsoft.teams", blocked = true) }
        IdentityReadability.note(app, capUnread = false)
        assertFalse(IdentityReadability.shouldShowRow(app, true))
    }
}
