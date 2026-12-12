/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import android.content.pm.PackageManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines
import com.baba.callvault.utils.safelog.templates.ShizukuLines
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rikka.shizuku.Shizuku

/**
 * BabApps #519 item 2 (OP9, 2026-12-04): a removal owed to Shizuku was kept in memory only, so an install over (a new app process)
 * dropped it with no line. It is now saved when it is owed and read back at the next start; the next stop or bind then settles it
 * and SAYS how (paid, paid by a fresh bind, or dropped because no server is left).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuOwedAcrossProcessTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val hung = CountDownLatch(1)

    @Before
    fun setUp() {
        BoundedCall.forgetForTest()
        ShizukuBackend.resetOwedRemovalForTest()
        ShizukuBackend.attach(app)
        mockkStatic(Shizuku::class)
        mockkObject(SetupLog)
        every { Shizuku.checkSelfPermission() } returns PackageManager.PERMISSION_GRANTED
        every { Shizuku.unbindUserService(any(), any(), any()) } returns Unit
    }

    @After
    fun tearDown() {
        hung.countDown()
        BoundedCall.forgetForTest()
        unmockkAll()
        ShizukuBackend.resetOwedRemovalForTest()
    }

    private fun stopOnWorker() {
        val returned = CountDownLatch(1)
        Thread { ShizukuBackend.stop(true); returned.countDown() }.apply { isDaemon = true }.start()
        assertTrue(returned.await(10, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun owedByAHungServer() {
        every { Shizuku.pingBinder() } answers {
            while (hung.count > 0) { try { hung.await(30, TimeUnit.SECONDS) } catch (_: InterruptedException) { } }
            false
        }
        stopOnWorker()
        assertTrue(ShizukuBackend.removalOwed())
    }

    /** What an install over does: the process (its memory) is gone; the saved file stays. */
    private fun aNewProcessStarts() {
        ShizukuBackend.forgetMemoryOfOwedRemovalForTest()
        assertFalse("the new process starts knowing nothing", ShizukuBackend.removalOwed())
        BoundedCall.forgetForTest()
        ShizukuBackend.attach(app) // only records the context: main never takes the lock
        ShizukuBackend.loadOwedOnce() // what the first bind or stop does, under the bind lock, off main
    }

    private fun said(template: com.baba.callvault.utils.safelog.templates.LogTemplate) =
        SafeLine.of(template).render()

    @Test
    fun anOwedRemovalSurvivesTheProcessAndIsSaidWhenFound() {
        owedByAHungServer()
        aNewProcessStarts()
        assertTrue("the debt is back", ShizukuBackend.removalOwed())
        verify(exactly = 1) { SetupLog.i(any(), match { it.render() == said(ShizukuLines.SB_OWED_RESTORED) }, any()) }
    }

    @Test
    fun theRestoredDebtIsPaidAndSaidByTheNextStopThatFindsTheServerAnswering() {
        owedByAHungServer()
        aNewProcessStarts()
        every { Shizuku.pingBinder() } returns true
        stopOnWorker()
        assertFalse(ShizukuBackend.removalOwed())
        verify(exactly = 1) { SetupLog.i(any(), match { it.render() == said(SetupLines.SB_OWED_PAID) }, any()) }
        aNewProcessStarts()
        assertFalse("a settled debt is not restored again", ShizukuBackend.removalOwed())
    }

    @Test
    fun theRestoredDebtIsDroppedWithItsReasonWhenNoServerIsLeft() {
        owedByAHungServer()
        aNewProcessStarts()
        BoundedCall.forgetForTest()
        every { Shizuku.pingBinder() } returns false
        stopOnWorker()
        assertFalse(ShizukuBackend.removalOwed())
        verify(exactly = 1) { SetupLog.i(any(), match { it.render() == said(SetupLines.SB_OWED_DROPPED_DEAD) }, any()) }
        aNewProcessStarts()
        assertFalse(ShizukuBackend.removalOwed())
    }

    @Test
    fun aBindThatFollowsTheNewProcessSettlesTheRestoredDebtAndTheFileFollows() {
        every { Shizuku.bindUserService(any(), any()) } returns Unit
        com.baba.callvault.data.AppPreferences(app).setPrivilegedMode(com.baba.callvault.data.PrivilegedMode.SHIZUKU)
        owedByAHungServer()
        aNewProcessStarts()
        hung.countDown()
        BoundedCall.forgetForTest()
        every { Shizuku.pingBinder() } returns true

        assertTrue(ShizukuBackend.start().ok)

        assertFalse(ShizukuBackend.removalOwed())
        io.mockk.verifyOrder {
            SetupLog.i(any(), match { it.render() == said(ShizukuLines.SB_OWED_RESTORED) }, any())
            SetupLog.i(any(), match { it.render() == said(SetupLines.SB_OWED_PAID_BY_BIND) }, any())
        }
        aNewProcessStarts()
        assertFalse("the settled debt is gone from the file too", ShizukuBackend.removalOwed())
    }

    @Test
    fun aStopThatMeetsADebtOnlyTheFileKnowsLoadsItAndClearsTheFile() {
        owedByAHungServer()
        ShizukuBackend.forgetMemoryOfOwedRemovalForTest() // a new process whose first call is a stop, before any attach
        BoundedCall.forgetForTest()
        every { Shizuku.pingBinder() } returns false
        stopOnWorker()
        verify(exactly = 1) { SetupLog.i(any(), match { it.render() == said(SetupLines.SB_OWED_DROPPED_DEAD) }, any()) }
        aNewProcessStarts()
        assertFalse("the file no longer says owed", ShizukuBackend.removalOwed())
    }

    @Test
    fun anUnreadableSavedDebtIsSaidNeverSilent() {
        val throwing = object : android.content.ContextWrapper(app) {
            override fun getApplicationContext() = this
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences = throw IllegalStateException("disk")
        }
        ShizukuBackend.forgetMemoryOfOwedRemovalForTest()
        ShizukuBackend.attach(throwing)
        ShizukuBackend.loadOwedOnce()
        verify(exactly = 1) { SetupLog.w(any(), match { it.render() == said(ShizukuLines.SB_OWED_UNREADABLE) }, any()) }
    }

    @Test
    fun aDebtSetBeforeTheAppContextIsKnownIsSaidAsNotSaved() {
        ShizukuBackend.detachContextForTest()
        owedByAHungServer()
        verify(exactly = 1) { SetupLog.w(any(), match { it.render() == said(ShizukuLines.SB_OWED_NOT_SAVED_NO_CONTEXT) }, any()) }
        ShizukuBackend.attach(app)
        ShizukuBackend.loadOwedOnce()
        aNewProcessStarts()
        assertTrue("the debt reached the file once the context was known", ShizukuBackend.removalOwed())
    }

    @Test
    fun attachNeverWaitsForTheBindLockSoMainCannotStallOnAColdStart() {
        ShizukuBackend.forgetMemoryOfOwedRemovalForTest()
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread { ShizukuBackend.underBindLockForTest { held.countDown(); release.await(10, TimeUnit.SECONDS) } }.apply { isDaemon = true; start() }
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS))
            val done = CountDownLatch(1)
            Thread { ShizukuBackend.attach(app); done.countDown() }.apply { isDaemon = true; start() }
            assertTrue("attach waited for the bind lock", done.await(1, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            holder.join(5_000)
        }
    }

    @Test
    fun aStartWithNothingOwedSaysNothing() {
        aNewProcessStarts()
        assertFalse(ShizukuBackend.removalOwed())
        verify(exactly = 0) { SetupLog.i(any(), match { it.render() == said(ShizukuLines.SB_OWED_RESTORED) }, any()) }
    }
}
