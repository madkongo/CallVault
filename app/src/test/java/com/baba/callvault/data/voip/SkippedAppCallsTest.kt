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

/** G03-A §2.3 (#433 comment 1, M11.3): the Home rows for app calls skipped because their app is switched off. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SkippedAppCallsTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val day = 24L * 60 * 60 * 1000

    @Before fun clear() { app.getSharedPreferences(SkippedAppCalls.PREFS, 0).edit().clear().commit() }

    @Test fun `one row per package, the latest skip, newest first`() {
        assertTrue(SkippedAppCalls.note(app, "com.microsoft.teams", 1_000))
        assertTrue(SkippedAppCalls.note(app, "com.google.android.apps.meetings", 2_000))
        assertTrue(SkippedAppCalls.note(app, "com.microsoft.teams", 3_000))
        assertEquals(
            listOf(SkippedAppCalls.Row("com.microsoft.teams", 3_000), SkippedAppCalls.Row("com.google.android.apps.meetings", 2_000)),
            SkippedAppCalls.rows(app, 4_000),
        )
    }

    @Test fun `a row expires after seven days`() {
        SkippedAppCalls.note(app, "com.microsoft.teams", 0)
        assertEquals(1, SkippedAppCalls.rows(app, 7 * day).size)
        assertEquals(0, SkippedAppCalls.rows(app, 7 * day + 1).size)
    }

    @Test fun `keep off removes the row and silences the package until its switch changes`() {
        SkippedAppCalls.note(app, "com.microsoft.teams", 1_000)
        assertTrue(SkippedAppCalls.keepOff(app, "com.microsoft.teams"))
        assertTrue(SkippedAppCalls.rows(app, 2_000).isEmpty())
        assertFalse("silenced: no new row", SkippedAppCalls.note(app, "com.microsoft.teams", 3_000))
        assertTrue(SkippedAppCalls.rows(app, 4_000).isEmpty())
        SkippedAppCalls.onSwitchChanged(app, "com.microsoft.teams")
        assertTrue(SkippedAppCalls.note(app, "com.microsoft.teams", 5_000))
        assertEquals(1, SkippedAppCalls.rows(app, 6_000).size)
    }

    @Test fun `turning the app on removes its row`() {
        SkippedAppCalls.note(app, "com.microsoft.teams", 1_000)
        SkippedAppCalls.onSwitchChanged(app, "com.microsoft.teams")
        assertTrue(SkippedAppCalls.rows(app, 2_000).isEmpty())
    }

    @Test fun `a reversed skip retracts only its own row`() {
        SkippedAppCalls.note(app, "com.microsoft.teams", 1_000)
        SkippedAppCalls.retract(app, "com.microsoft.teams", 999)
        assertEquals(1, SkippedAppCalls.rows(app, 2_000).size)
        SkippedAppCalls.retract(app, "com.microsoft.teams", 1_000)
        assertTrue(SkippedAppCalls.rows(app, 2_000).isEmpty())
    }
}
