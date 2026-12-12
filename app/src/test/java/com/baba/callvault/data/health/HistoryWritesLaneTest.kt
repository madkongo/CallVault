/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.testing.SharedStateReset
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** W5: a write stuck in a prefs commit (a disk write that never runs) must not keep the history lock for the next test or the shutdown reading. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HistoryWritesLaneTest {

    @Test
    fun `resetAll frees a write blocked while holding the history lock`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val inside = CountDownLatch(1)
        val freed = CountDownLatch(1)
        HistoryWrites.post(app) {
            synchronized(ExpectationHistory.LOCK) {
                inside.countDown()
                // like SharedPreferencesImpl.commit: waits on a latch nobody counts down, and gives up when interrupted
                try { CountDownLatch(1).await() } catch (_: InterruptedException) { /* commit stops waiting */ }
            }
            freed.countDown()
            true
        }
        assertTrue("the write started", inside.await(10, TimeUnit.SECONDS))

        SharedStateReset.resetAll()

        assertTrue("the lock holder was freed by the reset", freed.await(10, TimeUnit.SECONDS))
        val lockFree = CountDownLatch(1)
        Thread { synchronized(ExpectationHistory.LOCK) { lockFree.countDown() } }.apply { isDaemon = true }.start()
        assertTrue("the history lock is free", lockFree.await(5, TimeUnit.SECONDS))
    }
}
