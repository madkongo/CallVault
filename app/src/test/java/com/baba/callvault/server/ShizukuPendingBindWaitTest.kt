/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W3-G05 §5.3 (N2-016): a caller that finds a binding with no answer yet waits out THAT binding's own answer window (it may be 0 to
 * 5 s from its end, longer than the caller's own 10 s wait), then binds fresh ONCE. Before, it polled its own 10 s, returned false,
 * and never asked for a fresh bind. Driven through the real [RecorderBackend.ensureRunning]; only Shizuku's edge is faked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuPendingBindWaitTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val starts = AtomicInteger(0)

    /** The wait's own clock: a sleep moves it, so no test waits in real time (and a Robolectric clock does not follow Thread.sleep). */
    private var now = 1_000_000L

    private fun host(): IRecorderService {
        val binder: IBinder = mockk(relaxed = true) { every { isBinderAlive } returns true }
        return mockk(relaxed = true) {
            every { asBinder() } returns binder
            every { hostApkPath() } returns app.applicationInfo.sourceDir
        }
    }

    @Before
    fun setUp() {
        com.baba.callvault.server.ShizukuStatusRead.forgetForTest() // the status cache must not carry the last test's answer
        RecorderConnection.forceClear(TestDropReason.R)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        RecorderBackend.shizukuClock = { now }
        RecorderBackend.shizukuSleep = { now += it }
        mockkObject(ShizukuBackend)
        every { ShizukuBackend.isRunning() } returns true
        every { ShizukuBackend.hasPermission() } returns true
        every { ShizukuBackend.isInstalled(any()) } returns true
    }

    @After
    fun tearDown() {
        RecorderBackend.resetShizukuWaitSeams()
        RecorderConnection.forceClear(TestDropReason.R)
        unmockkAll()
    }

    /** A binding asked for [agoMs] before now that has delivered nothing. */
    private fun pendingBinding(agoMs: Long) = ShizukuStart.Bound(fresh = false, pendingSinceMs = now - agoMs)

    @Test
    fun `a pending binding that answers late is waited for past the callers own window, then a fresh bind answers`() {
        val fresh = host()
        every { ShizukuBackend.start() } answers {
            if (starts.incrementAndGet() == 1) pendingBinding(ShizukuBinding.ANSWER_TIMEOUT_MS - 700)
            else { RecorderConnection.onBinderReceived(fresh); ShizukuStart.Bound(fresh = true) }
        }

        // The caller's own wait (300 ms) ends before the binding's window does (about 700 ms left): it must outlast it.
        val ready = RecorderBackend.ensureRunning(app, shizukuBindWaitMs = 300)

        assertTrue("the second start() found the stale binding and bound fresh", ready)
        assertEquals(2, starts.get())
        assertEquals(ShizukuBind.ReadyBound, RecorderBackend.lastShizukuBind)
    }

    @Test
    fun `only one rebind per bring-up, then the caller's own window applies`() {
        every { ShizukuBackend.start() } answers {
            starts.incrementAndGet()
            pendingBinding(ShizukuBinding.ANSWER_TIMEOUT_MS - 500)
        }

        val ready = RecorderBackend.ensureRunning(app, shizukuBindWaitMs = 300)

        assertEquals(false, ready)
        assertEquals("a binding that never answers is rebound once, not in a loop", 2, starts.get())
        assertEquals(ShizukuBind.BindTimedOut, RecorderBackend.lastShizukuBind)
    }

    @Test
    fun `a stale host retired late in the wait gives its replacement a whole window`() {
        val staleAlive = java.util.concurrent.atomic.AtomicBoolean(true)
        val stale = mockk<IRecorderService>(relaxed = true) {
            every { asBinder() } returns mockk<IBinder>(relaxed = true) { every { isBinderAlive } answers { staleAlive.get() } }
            every { hostApkPath() } returns "/data/app/~~old==/com.baba.callvault-old==/base.apk"
            every { destroy() } answers { staleAlive.set(false); RecorderConnection.onBinderDied() }
        }
        every { ShizukuBackend.stop(any()) } just runs
        val begun = now
        var restartedAt = -1L
        every { ShizukuBackend.start() } answers {
            if (starts.incrementAndGet() == 2) restartedAt = now
            ShizukuStart.Bound(fresh = true)
        }
        var staleSent = false
        var freshSent = false
        RecorderBackend.shizukuSleep = {
            now += it
            // The stale process's binder lands late in the caller's 300 ms; the replacement needs 150 ms more, past the old deadline.
            if (!staleSent && now - begun >= 150) { staleSent = true; RecorderConnection.onBinderReceived(stale) }
            if (restartedAt > 0 && !freshSent && now - restartedAt >= 150) {
                freshSent = true
                RecorderConnection.onBinderReceived(host())
            }
        }

        val ready = RecorderBackend.ensureRunning(app, shizukuBindWaitMs = 300)

        assertTrue("the replacement was bound within its own window and was not cut by the old deadline", ready)
        assertEquals(2, starts.get())
    }

    @Test
    fun `a fresh bind keeps the callers own window and is not rebound`() {
        every { ShizukuBackend.start() } answers { starts.incrementAndGet(); ShizukuStart.Bound(fresh = true) }

        val ready = RecorderBackend.ensureRunning(app, shizukuBindWaitMs = 300)

        assertEquals(false, ready)
        assertEquals(1, starts.get())
        assertEquals(ShizukuBind.BindTimedOut, RecorderBackend.lastShizukuBind)
    }

    @Test
    fun `a calls STOP ends the wait for a pending binding at the next slice, with no rebind and not counted as a failure`() {
        every { ShizukuBackend.start() } answers {
            starts.incrementAndGet()
            pendingBinding(0)
        }
        val startedAt = now

        val ready = BringUpDeadline.withStop({ now - startedAt >= 1_000 }) {
            RecorderBackend.ensureRunning(app, shizukuBindWaitMs = 300)
        }

        assertEquals(false, ready)
        assertEquals("no rebind after the call's stop", 1, starts.get())
        assertTrue("the wait ended near the stop, not at the binding's window", now - startedAt < ShizukuBinding.ANSWER_TIMEOUT_MS / 2)
        assertEquals("STOPPED_BY_CALL", RecorderBackend.lastShizukuBind?.code)
    }

    @Test
    fun `a calls STOP ends the wait for the Shizuku lock`() {
        RecorderBackend.shizukuLockWaitMs = 5_000
        val held = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val holder = Thread { RecorderBackend.shizukuLock.lock(); held.countDown(); release.await(); RecorderBackend.shizukuLock.unlock() }
        holder.start()
        held.await()
        val t0 = System.nanoTime()
        try {
            val ready = BringUpDeadline.withStop({ true }) { RecorderBackend.ensureRunning(app, shizukuBindWaitMs = 300) }
            assertEquals(false, ready)
            assertEquals("a STOP-ended lock wait has its own word, not the timeout's", "STOPPED_BY_CALL", RecorderBackend.lastShizukuBind?.code)
        } finally {
            release.countDown(); holder.join(); RecorderBackend.shizukuLockWaitMs = 40_000L
        }
        assertTrue("ended well before the 5 s lock wait", (System.nanoTime() - t0) / 1_000_000 < 2_000)
        assertEquals(0, starts.get())
    }

    @Test
    fun `a binding that already delivered is reused as before`() {
        val delivered = host()
        every { ShizukuBackend.start() } answers {
            starts.incrementAndGet()
            RecorderConnection.onBinderReceived(delivered)
            ShizukuStart.Bound(fresh = false, pendingSinceMs = null)
        }

        assertTrue(RecorderBackend.ensureRunning(app, shizukuBindWaitMs = 300))
        assertEquals(1, starts.get())
    }
}
