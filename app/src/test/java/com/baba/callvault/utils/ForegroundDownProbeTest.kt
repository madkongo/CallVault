/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import androidx.work.ForegroundInfo
import com.baba.callvault.utils.ForegroundFakeWorld.Cmd
import com.baba.callvault.utils.ForegroundPromotion.DeferCause
import com.baba.callvault.utils.ForegroundPromotion.NotPromotedCause
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #576 r6 (design D6, §6 T8–T10, T27, T28): a first promotion starts only once the STOP probe proved Android's record down, with
 * evidence read only after the probe's send: a refusal of an unlisted record (not restricted), or a record listed after the send that
 * then goes. "Unlisted" alone, "listed once" alone and any read made before the send are never DOWN.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForegroundDownProbeTest {

    private val info = ForegroundInfo(42, android.app.Notification(), 0)

    @After
    fun tearDown() = ForegroundTestWorld.reset()

    private fun TestScope.world(): ForegroundFakeWorld = ForegroundFakeWorld(this).also { it.install() }

    private fun deferCause(r: Result<Unit>): DeferCause? = (r.exceptionOrNull() as? PromotionDeferred)?.reason

    private fun notPromotedCause(r: Result<Unit>): NotPromotedCause? = (r.exceptionOrNull() as? NotPromoted)?.reason

    @Test
    fun `T8b a refused probe under background restriction carries on without the foreground`() = runTest {
        val world = world()
        world.backgroundIdle = true
        world.restricted = true

        assertEquals(NotPromotedCause.RESTRICTED, notPromotedCause(world.promoteOnce(info)))
        assertEquals("a START was queued under restriction", 0, world.updates)
    }

    @Test
    fun `T8c a refused probe whose restriction cannot be read defers, never DOWN`() = runTest {
        val world = world()
        world.backgroundIdle = true
        world.restrictedFailure = IllegalStateException("no activity manager")

        assertEquals(DeferCause.PROBE_UNKNOWN, deferCause(world.promoteOnce(info)))
        assertEquals(0, world.updates)
    }

    @Test
    fun `T8d a refused probe whose record read answers nothing defers, never DOWN`() = runTest {
        val world = world()
        world.backgroundIdle = true
        ForegroundServiceStop.listedRead = { null }

        assertEquals(DeferCause.PROBE_UNKNOWN, deferCause(world.promoteOnce(info)))
        assertEquals(0, world.updates)
    }

    @Test
    fun `T9b a restart pending with no delay stays invisible, so two unlisted probes defer DOWN_NOT_PROVEN, and the next attempt proves it`() = runTest {
        val world = world()
        world.restartPendingWith(false, Cmd.START, Cmd.STOP)

        assertEquals(DeferCause.DOWN_NOT_PROVEN, deferCause(world.promoteOnce(info)))
        assertEquals("not exactly two probes", 2, world.probeSends)
        assertEquals(0, world.updates)

        world.runRestart()
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)
        assertTrue(world.promoteOnce(info).isSuccess)
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)
        assertEquals(emptyList<String>(), world.crashes)
    }

    @Test
    fun `T10 a record that handled the first probe before the read is proven by the second probe`() = runTest {
        val world = world()
        world.handleOnSend = 1

        assertTrue(world.promoteOnce(info).isSuccess)
        assertEquals(2, world.probeSends)
        assertEquals(emptyList<String>(), world.crashes)
    }

    @Test
    fun `T27 a record listed after the probe and still listed is not DOWN until it goes`() = runTest {
        val world = world()
        // A live instance with no run of ours (a late NOTIFY), whose main thread does not get to our STOP within the attempt.
        world.live = true
        world.startRequested = true
        world.mainPaused = true

        assertEquals(DeferCause.STOP_NOT_HANDLED, deferCause(world.promoteOnce(info)))
        assertEquals("a START was queued while the record was still listed", 0, world.updates)

        world.mainPaused = false
        world.handleAll()
        assertTrue(world.promoteOnce(info).isSuccess)
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)
        assertEquals(emptyList<String>(), world.crashes)
    }

    @Test
    fun `T28 a record listed only before the send is no evidence, so a delayed new record defers DOWN_NOT_PROVEN`() = runTest {
        val world = world()
        // R0 is listed, and goes just before our send; our STOP then lands on a new record that Android delays (unlisted).
        world.live = true
        world.startRequested = true
        var first = true
        world.beforeProbeSend = {
            if (first) {
                first = false
                world.bringDown()
                world.delayNextStart = true
            }
        }

        assertEquals(DeferCause.DOWN_NOT_PROVEN, deferCause(world.promoteOnce(info)))
        assertEquals(0, world.updates)

        world.runDelayed()
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)
        assertEquals(emptyList<String>(), world.crashes)
    }
}
