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
import com.baba.callvault.utils.HomeRegion
import com.baba.callvault.utils.NumberDataWarmup
import com.baba.callvault.utils.PhoneNumberManager
import org.junit.After
import org.junit.Assert.assertEquals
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

    /** IO work the checks ask for, captured instead of run, so no warm-up races these assertions. */
    private val queued = mutableListOf<Runnable>()

    @Before fun setUp() {
        PhoneNumberManager.resetForTest()
        queued.clear()
        NumberDataWarmup.ioForTest = java.util.concurrent.Executor { queued += it }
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

    @After fun tearDown() {
        NumberDataWarmup.ioForTest = null
    }

    @Test fun `every check asks for a refresh when the cached country is stale, even with nothing to compare (r3 M2)`() {
        AppPreferences(app).setVoipApplyIgnoredContactsEnabled(false)
        NumberDataWarmup.putCountryForTest(HomeRegion("IL", HomeRegion.Source.SIM), atMs = android.os.SystemClock.elapsedRealtime() - 25L * 60 * 60 * 1000)
        assertFalse(VoipIgnoredCallers.check(app, "+972541234567").ignored)
        assertTrue("a refresh was queued on IO", queued.isNotEmpty())
        assertEquals(HomeRegion("IL", HomeRegion.Source.STALE), NumberDataWarmup.cachedRegion())
    }

    @Test fun `isIgnored keeps its meaning for the existing callers, cold is not ignored`() {
        assertFalse(VoipIgnoredCallers.isIgnored(app, "+972541234567"))
        assertNull(PhoneNumberManager.peek())
    }
}
