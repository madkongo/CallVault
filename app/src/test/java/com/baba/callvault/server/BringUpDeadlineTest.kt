/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.AdbShell
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The G06-A r2 carry: the launcher's wait for the heavy ADB lock gets the CALL's stop. A STOP ends the wait and nothing is launched;
 * a caller with no call stop (the keep-alive, Settings) keeps the old "wait for the holder" exactly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BringUpDeadlineTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun `no call stop reads as never stopped, and the previous stop is restored on every exit`() {
        assertFalse(BringUpDeadline.isSet())
        assertFalse(BringUpDeadline.current()())
        runCatching { BringUpDeadline.withStop({ true }) { assertTrue(BringUpDeadline.current()()); error("x") } }
        assertFalse(BringUpDeadline.isSet())
        BringUpDeadline.withStop({ false }) {
            BringUpDeadline.withStop({ true }) { assertTrue(BringUpDeadline.current()()) }
            assertFalse(BringUpDeadline.current()())
        }
    }

    @Test
    fun `an unreadable stop does not stop`() {
        BringUpDeadline.withStop({ error("unreadable") }) { assertFalse(BringUpDeadline.current()()) }
    }

    @Test
    fun `a stopped call leaves the launcher's wait for a held heavy lock and launches nothing`() {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread {
            AdbShell.heavyAdbLock.withLockBlocking("a test holder") { held.countDown(); release.await(60, TimeUnit.SECONDS) }
        }.apply { isDaemon = true; start() }
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS))
            val launch = LaunchContext(BringUpCaller.OTHER)
            val result = AtomicReference<Boolean?>(null)
            val caller = Thread {
                result.set(BringUpDeadline.withStop({ true }) { RecorderServerLauncher.ensureServerRunning(app, launch, 1_000) })
            }.apply { isDaemon = true; start() }
            caller.join(30_000) // a bound for a hang only; the assertion is that it returned at all
            assertFalse("the caller returned instead of waiting for the holder", caller.isAlive)
            assertFalse(result.get()!!)
            assertFalse("nothing was launched", launch.launchedThisRun)
        } finally {
            release.countDown()
            holder.join(5_000)
        }
    }
}
