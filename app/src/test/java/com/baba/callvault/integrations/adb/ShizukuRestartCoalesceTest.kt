/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Sweep M3 (G05-B): a heal request that arrived while a heal was finishing (after it released the heavy ADB lock and told the user,
 * before its flag cleared) was dropped, so a second adbd restart left Shizuku down after "restarted" had been said. Now such requests
 * are coalesced: the running heal runs once more after it ends, however many came, and says so. The second run decides afresh (a
 * Shizuku that answers gets no notice: ShizukuHealPolicy). Through the real [ShizukuRestarter.healAfterAdbdRestart]; only the heal
 * body is faked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuRestartCoalesceTest {

    private val proven = ShizukuOrigin.Proven("/data/app/~~A==/moe.shizuku.privileged.api-B==")

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val runs = Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
    private val firstEntered = CountDownLatch(1)
    private val releaseFirst = CountDownLatch(1)
    private val secondDone = CountDownLatch(1)
    private val thirdDone = CountDownLatch(1)

    @Before
    fun setUp() {
        java.io.File(app.filesDir, "usb_debugging_events.txt").delete()
        ShizukuRestarter.resetForTest()
        mockkObject(ShizukuRestarter)
        every { ShizukuRestarter.healNow(any(), any(), any(), any()) } answers {
            runs += secondArg<String>() to thirdArg<Boolean>()
            when (runs.size) {
                1 -> { firstEntered.countDown(); releaseFirst.await(30, TimeUnit.SECONDS) }
                2 -> secondDone.countDown()
                3 -> thirdDone.countDown()
            }
            Unit
        }
    }

    @After
    fun tearDown() {
        releaseFirst.countDown()
        // Joined while healNow is still faked, so no heal thread outlives this test or reaches the real heal.
        ShizukuRestarter.resetForTest()
        unmockkAll()
        java.io.File(app.filesDir, "usb_debugging_events.txt").delete()
    }

    @Test
    fun `requests during a heal are not dropped, they run once more after it, coalesced`() {
        ShizukuRestarter.healAfterAdbdRestart(app, "closing the listener", underDialog = false, origin = proven)
        assertTrue(firstEntered.await(30, TimeUnit.SECONDS))

        ShizukuRestarter.healAfterAdbdRestart(app, "arming the listener", underDialog = true, origin = proven)
        ShizukuRestarter.healAfterAdbdRestart(app, "switching USB debugging", underDialog = false, origin = proven)
        releaseFirst.countDown()

        assertTrue("the second request was dropped", secondDone.await(30, TimeUnit.SECONDS))
        assertEquals(2, runs.size)
        assertEquals("closing the listener", runs[0].first)
        assertTrue(runs[1].first, runs[1].first.contains("arming the listener") && runs[1].first.contains("switching USB debugging"))
        assertEquals("not under a dialog unless every coalesced request was", false, runs[1].second)
        val timeline = UsbDebuggingEvents.readForReport(app).orEmpty()
        assertTrue(timeline, timeline.contains("Shizuku restart already running: it runs once more when it ends"))
    }

    @Test
    fun `after the heals end, a new request runs again`() {
        ShizukuRestarter.healAfterAdbdRestart(app, "first", underDialog = false, origin = proven)
        assertTrue(firstEntered.await(30, TimeUnit.SECONDS))
        ShizukuRestarter.healAfterAdbdRestart(app, "second", underDialog = false, origin = proven)
        releaseFirst.countDown()
        assertTrue(secondDone.await(30, TimeUnit.SECONDS))

        ShizukuRestarter.healAfterAdbdRestart(app, "third", underDialog = true, origin = proven)

        assertTrue(thirdDone.await(30, TimeUnit.SECONDS))
        assertEquals(listOf("first" to false, "second" to false, "third" to true), runs.toList())
    }
}
