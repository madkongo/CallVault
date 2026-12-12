/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.app.NotificationChannel
import android.app.NotificationManager
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * N2-019 r2 MEDIUM-2: the calls are marked as seen only when the notice can really be seen. A blocked channel or switched-off app
 * notifications make `notify` return normally and show nothing; the calls then stay unmarked (Home raises them) and one typed line names why.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BootUnlockNoticeSeenTest : BootUnlockRunBase() {
    private val call = LogCall(boot + 10_000, number = "+14155550102")
    private fun notShown(why: BootUnlockGap.Skip) = has(SafeLine.of(WdLines.BG_COUNT_UNKNOWN, Arg.code(why)))

    @Test fun `a blocked info channel marks nothing and says CHANNEL_OFF`() {
        manager.createNotificationChannel(NotificationChannel("health_info", "Info", NotificationManager.IMPORTANCE_NONE))
        logOf(call)
        run()
        assertTrue("a call nobody could see must not be marked: ${observed()}", observed().isEmpty())
        assertTrue(log(), notShown(BootUnlockGap.Skip.CHANNEL_OFF))
    }

    @Test fun `switched-off app notifications mark nothing and say NOTIFICATIONS_OFF`() {
        shadowOf(manager).setNotificationsEnabled(false)
        logOf(call)
        run()
        assertTrue(observed().isEmpty())
        assertTrue(log(), notShown(BootUnlockGap.Skip.NOTIFICATIONS_OFF))
    }

    @Test fun `a denied permission marks nothing and names the permission`() {
        shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        logOf(call)
        run()
        assertTrue(observed().isEmpty())
        assertTrue(log(), notShown(BootUnlockGap.Skip.POST_NOTIFICATIONS_DENIED))
    }

    @Test fun `a low-importance channel still shows the notice, so the calls are marked`() {
        manager.createNotificationChannel(NotificationChannel("health_info", "Info", NotificationManager.IMPORTANCE_LOW))
        logOf(call)
        run()
        assertEquals(1, posted().size)
        assertEquals(listOf(endOf(call)), observed())
    }
}
