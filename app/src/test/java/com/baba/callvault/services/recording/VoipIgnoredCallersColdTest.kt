/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.AppPreferences.IgnoreContactsMode
import com.baba.callvault.utils.PhoneNumberManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * G03-B r2, Kotlin M1: the app-call start check runs on the main thread (VoipCallDetector's handler). It must never build
 * the number library there nor read a binder. A cold library answers "not ignored" (UNSURE = record) and says so, so
 * the coordinator can re-check on IO once the warm-up is done.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipIgnoredCallersColdTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before fun setUp() {
        PhoneNumberManager.resetForTest()
        val prefs = AppPreferences(app)
        prefs.setVoipApplyIgnoredContactsEnabled(true)
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.SELECTED)
        prefs.setIgnoredContactsIncoming(setOf("+972541234567"))
        shadowOf(app).denyPermissions(Manifest.permission.READ_CONTACTS)
    }

    @Test fun `a cold library answers not ignored, cold, and builds nothing on the calling thread`() {
        val check = VoipIgnoredCallers.check(app, "+972541234567")
        assertFalse(check.ignored)
        assertTrue(check.cold)
        assertNull("the start check must not create the number library", PhoneNumberManager.peek())
    }

    @Test fun `isIgnored keeps its meaning for the existing callers, cold is not ignored`() {
        assertFalse(VoipIgnoredCallers.isIgnored(app, "+972541234567"))
        assertNull(PhoneNumberManager.peek())
    }
}
