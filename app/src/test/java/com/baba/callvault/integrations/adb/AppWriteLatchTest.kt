/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.os.Build
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #407: the refusal is remembered per build, and told once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppWriteLatchTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Before
    fun clean() {
        context.getSharedPreferences("cv_adb_write_block", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun latch(fingerprint: String = "build-A", sdk: Int = 37) = PrefsAppWriteLatch(context, fingerprint, sdk, firstBlockableSdk = 37)

    @Test
    fun `a build that has never refused is unknown on Android 17 and assumed fine before it`() {
        assertEquals(AppWriteState.UNKNOWN, latch(sdk = 37).state())
        assertEquals(AppWriteState.WORKS, latch(sdk = 36).state())
    }

    @Test
    fun `a refusal is remembered across a restart, and only the first one is new`() {
        assertTrue(latch().markBlocked("SecurityException: MANAGE_DEBUGGING"))
        assertFalse(latch().markBlocked("again"))
        assertEquals(AppWriteState.BLOCKED, latch().state())
    }

    @Test
    fun `a different build gets another try`() {
        latch("build-A").markBlocked("x")
        assertEquals(AppWriteState.UNKNOWN, latch("build-B").state())
        assertEquals(AppWriteState.BLOCKED, latch("build-A").state())
    }

    @Test
    fun `a write that works after all clears the refusal for that build`() {
        latch().markBlocked("x")
        latch().markWorks()
        assertEquals(AppWriteState.WORKS, latch().state())
    }

    @Test
    fun `the user is told once per build`() {
        assertTrue(AdbWriteBlockNotice.shouldTell(context, "build-A"))
        assertFalse(AdbWriteBlockNotice.shouldTell(context, "build-A"))
        assertTrue(AdbWriteBlockNotice.shouldTell(context, "build-B"))
    }

    @Test
    fun `the real fingerprint is what the default latch keys on`() {
        PrefsAppWriteLatch(context, sdk = 37, firstBlockableSdk = 37).markBlocked("x")
        assertEquals(AppWriteState.BLOCKED, PrefsAppWriteLatch(context, Build.FINGERPRINT, 37, 37).state())
    }
}
