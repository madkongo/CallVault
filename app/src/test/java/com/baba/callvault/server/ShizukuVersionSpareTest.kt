/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import android.media.AudioManager
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.BuildConfig
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.services.recording.OrphanRecorderSession
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W3-G05 §14.3 (H4/H5, N2-014, #238), through the real [RecorderBackend.ensureRunning] and the real [StaleDaemonClearing]: when the
 * Shizuku host the app last bound was another version and no binder is held, a bind would replace it (Shizuku's own version
 * replacement ends it). If it is recording the call in progress (a growing staging file and a call up), no bind is made and the
 * call's capture stands down quietly ([RecorderBackend.recordingDaemonSpared]). Only Shizuku's edge and the audio mode are faked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuVersionSpareTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val starts = AtomicInteger(0)
    private lateinit var staging: File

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
        SpareMemory.shared.reset()
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        AppPreferences(app).setShizukuHostVersion(0)
        mockkObject(ShizukuBackend)
        every { ShizukuBackend.isRunning() } returns true
        every { ShizukuBackend.hasPermission() } returns true
        every { ShizukuBackend.isInstalled(any()) } returns true
        every { ShizukuBackend.start() } answers {
            starts.incrementAndGet()
            RecorderConnection.onBinderReceived(host())
            ShizukuStart.Bound(fresh = true)
        }
        staging = File(app.cacheDir, "g05c-staging.m4a").apply { writeBytes(ByteArray(2_000)) }
        OrphanRecorderSession.noteSessionStarted(app, staging)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(TestDropReason.R)
        SpareMemory.shared.reset()
        staging.delete()
        unmockkAll()
    }

    private fun callUp(up: Boolean) {
        (app.getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager).mode =
            if (up) AudioManager.MODE_IN_CALL else AudioManager.MODE_NORMAL
    }

    private fun stagingOld() { staging.setLastModified(System.currentTimeMillis() - 60_000) }

    @Test
    fun `a host of another version recording the call is left alone with no bind, and the capture stands down`() {
        callUp(true)

        val ready = RecorderBackend.ensureRunning(app)

        assertFalse(ready)
        assertEquals("no bind was made over the recording host", 0, starts.get())
        assertEquals(ShizukuBind.SparedRecordingHost, RecorderBackend.lastShizukuBind)
        assertTrue("recordingDaemonSpared reads the Shizuku run in Shizuku mode", RecorderBackend.recordingDaemonSpared(app))
    }

    @Test
    fun `the same version binds as before, and adopts the running host`() {
        callUp(true)
        AppPreferences(app).setShizukuHostVersion(BuildConfig.VERSION_CODE)

        assertTrue(RecorderBackend.ensureRunning(app))

        assertEquals(1, starts.get())
        assertFalse(RecorderBackend.recordingDaemonSpared(app))
    }

    @Test
    fun `an earlier call's staging file is not spared, the bind replaces the host`() {
        callUp(true)
        stagingOld()

        assertTrue(RecorderBackend.ensureRunning(app))

        assertEquals(1, starts.get())
    }

    @Test
    fun `no call up is not spared even with a growing file`() {
        callUp(false)

        assertTrue(RecorderBackend.ensureRunning(app))

        assertEquals(1, starts.get())
    }

    @Test
    fun `a withdrawn spare binds`() {
        callUp(true)
        SpareMemory.shared.noteRejected()

        assertTrue(RecorderBackend.ensureRunning(app))

        assertEquals(1, starts.get())
    }

    @Test
    fun `a spared run followed by a bring-up that never got the lock is not spared`() {
        callUp(true)
        assertFalse(RecorderBackend.ensureRunning(app))
        assertTrue(RecorderBackend.recordingDaemonSpared(app))

        // The next call's bring-up gives up at the lock: a different, unrelated outcome. The old spare must not carry over.
        RecorderBackend.shizukuLockWaitMs = 50
        val held = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val holder = Thread { RecorderBackend.shizukuLock.lock(); held.countDown(); release.await(); RecorderBackend.shizukuLock.unlock() }
        holder.start()
        held.await()
        try {
            assertFalse(RecorderBackend.ensureRunning(app))
        } finally {
            release.countDown(); holder.join(); RecorderBackend.shizukuLockWaitMs = 40_000L
        }

        assertEquals(ShizukuBind.LockTimedOut, RecorderBackend.lastShizukuBind)
        assertFalse("a stale spare must not stand an unrelated call down", RecorderBackend.recordingDaemonSpared(app))
    }

    @Test
    fun `a call's spare stands while another thread's bring-up throws, and while one gets no lock`() {
        callUp(true)
        assertFalse(RecorderBackend.ensureRunning(app))
        assertTrue(RecorderBackend.recordingDaemonSpared(app))

        // An unrelated caller (the keep-alive rewarm) brings up on its own thread and throws, between the call's bring-up and its read.
        callUp(false)
        every { ShizukuBackend.start() } throws IllegalStateException("edge failed")
        val other = Thread { runCatching { RecorderBackend.ensureRunning(app) } }
        other.start(); other.join()

        assertTrue("another caller's throw must not undo this call's spare (a second voice capture drops the user's side)",
            RecorderBackend.recordingDaemonSpared(app))
    }

    @Test
    fun `a spared run followed by a bring-up that throws is not spared`() {
        callUp(true)
        assertFalse(RecorderBackend.ensureRunning(app))
        assertTrue(RecorderBackend.recordingDaemonSpared(app))

        callUp(false)
        every { ShizukuBackend.start() } throws IllegalStateException("edge failed")
        runCatching { RecorderBackend.ensureRunning(app) }

        assertFalse("a stale spare must not stand an unrelated call down", RecorderBackend.recordingDaemonSpared(app))
    }

    @Test
    fun `an absent version record reads as changed`() {
        callUp(true)
        assertEquals(0, AppPreferences(app).getShizukuHostVersion())

        assertFalse(RecorderBackend.ensureRunning(app))

        assertEquals(0, starts.get())
    }

    @Test
    fun `the spare ends with the call, the next bring-up binds and recordingDaemonSpared is false again`() {
        callUp(true)
        assertFalse(RecorderBackend.ensureRunning(app))
        assertTrue(RecorderBackend.recordingDaemonSpared(app))

        callUp(false)
        assertTrue(RecorderBackend.ensureRunning(app))

        assertFalse(RecorderBackend.recordingDaemonSpared(app))
    }

    @Test
    fun `a spared run is not a bind failure for the health counters`() {
        callUp(true)
        ShizukuRecorderHealth.reset()

        RecorderBackend.ensureRunning(app)

        assertEquals(0, ShizukuRecorderHealth.counts().bindTimeouts)
    }

    @Test
    fun `a standalone run never reads a Shizuku spare`() {
        callUp(true)
        RecorderBackend.ensureRunning(app)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)

        assertFalse(RecorderBackend.recordingDaemonSpared(app))
    }

    @Test
    fun `a spare check that cannot read its facts binds as before and says so, it never throws into the call path`() {
        callUp(true)
        mockkObject(OrphanRecorderSession)
        every { OrphanRecorderSession.sessionStagingPath(any()) } throws IllegalStateException("prefs unreadable")

        val ready = RecorderBackend.ensureRunning(app)

        assertTrue("an unreadable fact is today's behaviour: bind", ready)
        assertEquals(1, starts.get())
        assertFalse(RecorderBackend.recordingDaemonSpared(app))
    }
}
