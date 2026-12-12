/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.BoundedCall
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #505 r3 (N2): a read that began before Shizuku died must not refill the cache after the death. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuStatusDeathRaceTest {

    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Before fun setUp() { BoundedCall.forgetForTest(); ShizukuStatusRead.forgetForTest() }

    @After fun tearDown() { ShizukuStatusRead.forgetForTest(); BoundedCall.forgetForTest() }

    private fun <T> onWorker(block: () -> T): T {
        val out = AtomicReference<T>()
        val done = CountDownLatch(1)
        Thread { out.set(block()); done.countDown() }.apply { isDaemon = true }.start()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        return out.get()
    }

    @Test fun `a read that began before the death is not served after it`() {
        // The reader is the binder call: Shizuku dies while it is in flight, then it returns the old answer.
        ShizukuStatusRead.reader = { ShizukuBackend.onShizukuDied(); ShizukuStatus.READY }
        assertEquals(ShizukuStatus.READY, onWorker { ShizukuStatusRead.status(app) }) // the caller that asked gets its own answer
        ShizukuStatusRead.reader = { ShizukuStatus.NOT_RUNNING }

        assertEquals("a reading from before the death must not be cached", ShizukuStatus.NOT_RUNNING, onWorker { ShizukuStatusRead.status(app) })
    }
}
