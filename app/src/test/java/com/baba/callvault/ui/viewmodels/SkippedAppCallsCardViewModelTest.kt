/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.voip.IdentityReadability
import com.baba.callvault.data.voip.SkippedAppCalls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G03-A §2.3 / §2.6 (#433 comment 1): the Home rows' actions do what they say. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SkippedAppCallsCardViewModelTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before fun clear() {
        app.getSharedPreferences(SkippedAppCalls.PREFS, 0).edit().clear().commit()
        app.getSharedPreferences(IdentityReadability.PREFS, 0).edit().clear().commit()
        AppPreferences(app).setVoipExcludedPackages(setOf("com.microsoft.teams"))
    }

    private fun settle(block: () -> Unit) {
        block()
        // viewModelScope IO work: wait briefly for it, bounded.
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
    }

    @Test fun `turn on records the app again and removes its row`() {
        SkippedAppCalls.note(app, "com.microsoft.teams", System.currentTimeMillis())
        val vm = SkippedAppCallsCardViewModel(app)
        settle { vm.turnOn("com.microsoft.teams") }
        assertFalse("com.microsoft.teams" in AppPreferences(app).getVoipExcludedPackages())
        assertTrue(SkippedAppCalls.rows(app, System.currentTimeMillis()).isEmpty())
    }

    @Test fun `keep off leaves the app off and removes the row`() {
        SkippedAppCalls.note(app, "com.microsoft.teams", System.currentTimeMillis())
        val vm = SkippedAppCallsCardViewModel(app)
        settle { vm.keepOff("com.microsoft.teams") }
        assertEquals(setOf("com.microsoft.teams"), AppPreferences(app).getVoipExcludedPackages())
        assertTrue(SkippedAppCalls.rows(app, System.currentTimeMillis()).isEmpty())
    }

    @Test fun `the unreadable note shows only to a user with an app switched off`() {
        repeat(IdentityReadability.THRESHOLD) { IdentityReadability.note(app, true) }
        val vm = SkippedAppCallsCardViewModel(app)
        settle { vm.refresh() }
        assertTrue(vm.showUnreadable.value)
        AppPreferences(app).setVoipExcludedPackages(emptySet())
        settle { vm.refresh() }
        assertFalse(vm.showUnreadable.value)
    }
}
