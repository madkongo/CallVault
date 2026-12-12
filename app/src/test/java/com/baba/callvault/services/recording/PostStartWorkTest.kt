/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.RecorderServerLauncher
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * W3-G06 §2.9 with G06-B2 r2 Kotlin M2 and general M4: the post-start work belongs to one call. Once that call has ended it never takes
 * the heavy ADB lock and never releases WD; every outcome is an always-on line; requests are coalesced.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PostStartWorkTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private var released = 0

    @Before
    fun setUp() {
        PostStartWork.release()
        mockkObject(RecorderServerLauncher)
        every { RecorderServerLauncher.applyWdPolicyAfterStart(any(), any()) } answers {
            val live = secondArg<() -> Boolean>()
            if (live()) { released++; true } else false
        }
    }

    @After
    fun tearDown() {
        PostStartWork.release()
        unmockkAll()
    }

    private fun log() = UsbDebuggingEvents.readForReport(app).orEmpty()

    @Test
    fun `a live call - the refresh and the release run, and say so`() {
        PostStartWork.run(app, ended = { false })
        assertTrue(released == 1)
        assertTrue(log().contains("post-start work ran: USB refresh and WD release"))
    }

    @Test
    fun `a call that ended before the work ran - no lock, no release, a line`() {
        PostStartWork.run(app, ended = { true })
        verify(exactly = 0) { RecorderServerLauncher.applyWdPolicyAfterStart(any(), any()) }
        assertTrue(log().contains("post-start work skipped: the call ended before it ran"))
    }

    @Test
    fun `a call that ends while the work waits for the heavy lock - it leaves, never takes it`() {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread { AdbShell.heavyAdbLock.withLockBlocking("a test holder") { held.countDown(); release.await(30, TimeUnit.SECONDS) } }
            .apply { isDaemon = true; start() }
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS))
            var ended = false
            var asks = 0
            PostStartWork.run(app, ended = { asks++; if (asks > 2) ended = true; ended })
            verify(exactly = 0) { RecorderServerLauncher.applyWdPolicyAfterStart(any(), any()) }
            assertTrue(log().contains("post-start work skipped: the call ended while it waited for the heavy ADB lock"))
        } finally {
            release.countDown()
            holder.join(5_000)
        }
    }

    @Test
    fun `a call that ends between the refresh and the release - the release is skipped`() {
        var ended = false
        every { RecorderServerLauncher.applyWdPolicyAfterStart(any(), any()) } answers {
            ended = true // the STOP lands while the refresh runs
            if (secondArg<() -> Boolean>()()) { released++; true } else false
        }
        PostStartWork.run(app, ended = { ended })
        assertTrue(released == 0)
        assertTrue(log().contains("the WD release was skipped (the call ended)"))
    }

    @Test
    fun `requests are coalesced - a second claim while one is held is folded`() {
        assertTrue(PostStartWork.claim(app))
        assertFalse(PostStartWork.claim(app))
        assertTrue(log().contains("folded into it"))
        PostStartWork.release()
        assertTrue(PostStartWork.claim(app))
    }
}
