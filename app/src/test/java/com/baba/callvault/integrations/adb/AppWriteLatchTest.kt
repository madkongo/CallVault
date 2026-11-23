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

    private fun latch(fingerprint: String = "build-A") = PrefsAppWriteLatch(context, fingerprint)

    @Test
    fun `every build is unknown until an app write has really worked, whatever its Android version`() {
        assertEquals(AppWriteState.UNKNOWN, latch().state())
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
    fun `the user is told once per build, and only a notice that was really shown counts as told`() {
        assertFalse(AdbWriteBlockNotice.wasTold(context, "build-A"))
        AdbWriteBlockNotice.markTold(context, "build-A")
        assertTrue(AdbWriteBlockNotice.wasTold(context, "build-A"))
        assertFalse(AdbWriteBlockNotice.wasTold(context, "build-B"))
    }

    @Test
    fun `a notice that could not be posted is not marked as told`() {
        assertFalse(AdbWriteBlockNotice.tellOnce(context, post = { false }, fingerprint = "build-A"))
        assertFalse(AdbWriteBlockNotice.wasTold(context, "build-A"))
        assertTrue(AdbWriteBlockNotice.tellOnce(context, post = { true }, fingerprint = "build-A"))
        assertFalse("not posted again", AdbWriteBlockNotice.tellOnce(context, post = { error("must not post") }, fingerprint = "build-A"))
    }

    @Test
    fun `the real fingerprint is what the default latch keys on`() {
        PrefsAppWriteLatch(context).markBlocked("x")
        assertEquals(AppWriteState.BLOCKED, PrefsAppWriteLatch(context, Build.FINGERPRINT).state())
    }
}
