/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.data.SchemaGuard
import com.baba.callvault.testing.IsolatedDbRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * G17-C r3 (general r2 L1 + L2): the damaged-library and HELD notices have their own slot, 4750 (AIDL-SLOTS.md), so the downgrade
 * notice (4744) and they never replace or cancel each other; and a HELD library is told outside the app too, because transcription,
 * the catalog and Drive copies are paused while it is held. The ids are literal here on purpose: the slot is the registry's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NewerDataNoticeTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager get() = shadowOf(context.getSystemService(NotificationManager::class.java))
    private val dir: File get() = context.getDatabasePath("recordings.db").parentFile!!

    @Before
    fun grant() {
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        context.getSystemService(NotificationManager::class.java).cancelAll()
    }

    private fun title(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TITLE).toString()

    @Test
    fun `the damaged-library notice is posted on 4750, not on the downgrade slot`() {
        NewerDataNotice.postCorrupt(context)

        val n = manager.getNotification(LIBRARY_SLOT)
        assertNotNull("posted on its own slot", n)
        assertEquals(context.getString(R.string.aside_corrupt_title), title(n!!))
        assertNull("the downgrade slot stays free", manager.getNotification(DOWNGRADE_SLOT))
    }

    @Test
    fun `cancelling the downgrade notice leaves a current damaged-library notice`() {
        NewerDataNotice.postCorrupt(context)
        NewerDataNotice.cancel(context)
        assertNotNull(manager.getNotification(LIBRARY_SLOT))
    }

    @Test
    fun `a held library is told by a notice on 4750, once per process`() {
        dir.mkdirs()
        File(dir, "recordings.db-wal").writeBytes(ByteArray(32) { 0x22 }) // a live -wal, no main file, no journal: HELD
        SchemaGuard.resetForTest()

        assertTrue(SchemaGuard.verdict(context, SchemaGuard.Db.RECORDINGS) is SchemaGuard.Verdict.Held)

        val n = manager.getNotification(LIBRARY_SLOT)
        assertNotNull("HELD is told outside the app", n)
        assertEquals(context.getString(R.string.newer_data_held_title), title(n!!))
        assertEquals("one notice", 1, manager.allNotifications.size)
    }

    private companion object {
        const val DOWNGRADE_SLOT = 4744
        const val LIBRARY_SLOT = 4750
    }
}
