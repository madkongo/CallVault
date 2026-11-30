/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** The fence's one settle wait (W3-G13 §16.4). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class LockedActionSettleTest {

    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val looper = Looper.getMainLooper()

    @Test
    fun `the unlock broadcast reads again at once and reports once`() {
        val reports = mutableListOf<Boolean>()
        var reads = 0
        LockedActionSettle(app, Handler(looper)).settle({ reads++; LockReading.UNLOCKED }, { reports += it })
        app.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
        shadowOf(looper).idle()
        assertEquals(listOf(true), reports)
        assertEquals(1, reads)
        // The 500 ms timer was cancelled: nothing more arrives.
        shadowOf(looper).idleFor(Duration.ofMillis(800))
        assertEquals(listOf(true), reports)
        assertEquals(1, reads)
    }

    @Test
    fun `no broadcast reads once after 500 ms and a locked read refuses`() {
        val reports = mutableListOf<Boolean>()
        LockedActionSettle(app, Handler(looper)).settle({ LockReading.LOCKED }, { reports += it })
        shadowOf(looper).idleFor(Duration.ofMillis(LockedActionFence.SETTLE_MS - 50))
        assertTrue("nothing before the wait is over", reports.isEmpty())
        shadowOf(looper).idleFor(Duration.ofMillis(100))
        assertEquals(listOf(false), reports)
    }

    @Test
    fun `an unreadable lock after the wait refuses`() {
        val reports = mutableListOf<Boolean>()
        LockedActionSettle(app, Handler(looper)).settle({ LockReading.UNKNOWN }, { reports += it })
        shadowOf(looper).idleFor(Duration.ofMillis(600))
        assertEquals(listOf(false), reports)
    }
}
