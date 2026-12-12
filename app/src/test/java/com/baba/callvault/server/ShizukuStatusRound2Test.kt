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

/** BabApps #505 r2 (M1, M2): what the cache may and may not serve. The reads run on a worker (the test thread is the main thread). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuStatusRound2Test {

    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Before fun setUp() { BoundedCall.forgetForTest(); ShizukuStatusRead.forgetForTest() }

    @After fun tearDown() { ShizukuStatusRead.forgetForTest(); BoundedCall.forgetForTest() }

    private fun <T> onWorker(block: () -> T): T {
        val out = AtomicReference<T>()
        val done = CountDownLatch(1)
        Thread { out.set(block()); done.countDown() }.apply { isDaemon = true }.start()
        assertTrue("the read must come back", done.await(10, TimeUnit.SECONDS))
        return out.get()
    }

    @Test fun `the call path never reuses a cached not-answering`() {
        ShizukuStatusRead.reader = { error("slow moment") }
        assertEquals(ShizukuStatusReading.NotAnswering, onWorker { ShizukuStatusRead.read(app) })
        ShizukuStatusRead.reader = { ShizukuStatus.READY } // the server answers again, inside the cache window

        assertEquals(ShizukuStatus.READY, onWorker { ShizukuStatusRead.statusBounded(app) })
    }

    @Test fun `the call path may serve a cached READY`() {
        var asked = 0
        ShizukuStatusRead.reader = { asked++; ShizukuStatus.READY }
        onWorker { ShizukuStatusRead.statusBounded(app); ShizukuStatusRead.statusBounded(app) }
        assertEquals(1, asked)
    }

    @Test fun `a reading from before Shizuku died is not served after the death`() {
        ShizukuStatusRead.reader = { ShizukuStatus.READY }
        assertEquals(ShizukuStatus.READY, onWorker { ShizukuStatusRead.status(app) })
        ShizukuBackend.onShizukuDied()
        ShizukuStatusRead.reader = { ShizukuStatus.NOT_RUNNING }

        assertEquals(ShizukuStatus.NOT_RUNNING, onWorker { ShizukuStatusRead.status(app) })
    }

    @Test fun `a fresh read never comes from the cache`() {
        ShizukuStatusRead.reader = { ShizukuStatus.READY }
        onWorker { ShizukuStatusRead.status(app) }
        ShizukuStatusRead.reader = { ShizukuStatus.NOT_RUNNING }

        assertEquals(ShizukuStatus.NOT_RUNNING, onWorker { ShizukuStatusRead.statusFresh(app) })
    }
}
