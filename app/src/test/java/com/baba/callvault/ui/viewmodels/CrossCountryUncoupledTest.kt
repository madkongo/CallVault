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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G09-A (BabApps N2-079, #79): the international-calls switch is its own switch. The call path already reads it alone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CrossCountryUncoupledTest {

    @Test
    fun `turning off hidden-number skipping leaves the international-calls switch as it was`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = AppPreferences(app)
        prefs.setIgnoreAnonymousIncomingEnabled(true)
        prefs.setIgnoreCrossCountryIncomingEnabled(true)

        SettingsViewModel(app).setIgnoreAnonymousIncoming(false)

        assertTrue(prefs.isIgnoreCrossCountryIncomingEnabled())
        assertFalse(prefs.isIgnoreAnonymousIncomingEnabled())
    }
}
