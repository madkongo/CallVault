/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.AdbShell
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #496 (design E2 R2-M1): the pairing refresh's relaunch ends its wait for the heavy ADB lock the moment its stop says so. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RelaunchLockStopTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test
    fun aStopEndsTheLaunchersWaitWhileAnotherHoldsTheLock() {
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stillHolding = AtomicBoolean(false)
        val holder = Thread {
            AdbShell.heavyAdbLock.withLockBlocking("test holder") {
                stillHolding.set(true)
                holding.countDown()
                release.await(5, TimeUnit.SECONDS) // a safety bound only: a working stop returns long before it
                stillHolding.set(false)
            }
        }.apply { isDaemon = true; start() }
        assertTrue(holding.await(5, TimeUnit.SECONDS))
        var consulted = 0
        val result = RelaunchLockStop.withStop({ consulted++; true }) {
            RecorderServerLauncher.ensureServerRunning(context, LaunchContext(BringUpCaller.OFFLINE_RECORDING), 1_000L)
        }
        val holderStillHeldIt = stillHolding.get()
        release.countDown()
        holder.join(5_000)
        assertFalse(result)
        assertTrue("the stop was never asked", consulted > 0)
        assertTrue("the launcher returned only after the holder let go: the stop did not end the wait", holderStillHeldIt)
    }

    @Test
    fun withNoStopSetNothingIsStopped() = assertFalse(RelaunchLockStop.current()())

    @Test
    fun theStopIsRestoredAfterTheBlockAndAfterAThrow() {
        RelaunchLockStop.withStop({ true }) { assertTrue(RelaunchLockStop.current()()) }
        runCatching { RelaunchLockStop.withStop({ true }) { error("boom") } }
        assertFalse(RelaunchLockStop.current()())
    }

    @Test
    fun aThrowingStopCountsAsNotStopped() = assertEquals(false, RelaunchLockStop.withStop({ error("x") }) { RelaunchLockStop.current()() })
}
