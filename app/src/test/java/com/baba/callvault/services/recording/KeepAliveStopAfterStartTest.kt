/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.server.ModeSwitchRunner
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rikka.shizuku.Shizuku

/**
 * BabApps #531: a failed mode switch started the keep-alive (startForegroundService) and its restore stopped it 10 ms later with a
 * bare stopService, before onStartCommand had reached startForeground. Android then brings the service down "while still waiting
 * for start foreground" and kills the app with ForegroundServiceDidNotStartInTimeException (OP9, 2026-12-07, twice in two tries).
 *
 * The rule: a stop never reaches Android as a bare stopService while a foreground start is owed; it goes as a STOP action the
 * service handles after that start's startForeground, and it stops only its own start id, so a later start survives it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepAliveStopAfterStartTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        ModeSwitchRunner.resetForTest()
        com.baba.callvault.server.RecorderConnection.onDeath = null
        com.baba.callvault.server.RecorderConnection.onConnected = null
        AppPreferences(app).setRecordingState(RecordingState.ACTIVE)
        shadowOf(app).clearStartedServices()
        KeepAliveStop.resetForTest()
        mockkStatic(Shizuku::class)
        every { Shizuku.pingBinder() } returns false
    }

    @After
    fun tearDown() {
        KeepAliveStop.resetForTest()
        ModeSwitchRunner.resetForTest()
        unmockkAll()
    }

    @Test
    fun `a stop right after a start is sent as a stop action, never as a bare stopService`() {
        // The crash's order: completeSwitch's own start, then the restore's stop, before the service has run onStartCommand.
        assertTrue(DaemonKeepAliveService.startOnce(app, retryAttempt = 0, fromSwitch = true))
        val start = shadowOf(app).nextStartedService
        assertEquals(DaemonKeepAliveService::class.java.name, start?.component?.className)

        DaemonKeepAliveService.stop(app)

        assertNull("a bare stopService while the start still owes startForeground crashes the app", shadowOf(app).nextStoppedService)
        val stop = shadowOf(app).nextStartedService
        assertNotNull("the stop must reach the service as a start command, after the pending start", stop)
        assertEquals(DaemonKeepAliveService::class.java.name, stop?.component?.className)
        assertEquals("com.baba.callvault.KEEP_ALIVE_STOP", stop?.action)
    }

    @Test
    fun `a stop when the keep-alive is neither running nor starting stays a plain stopService and starts nothing`() {
        DaemonKeepAliveService.stop(app)

        assertNull("nothing may be created just to be stopped", shadowOf(app).nextStartedService)
        assertEquals(DaemonKeepAliveService::class.java.name, shadowOf(app).nextStoppedService?.component?.className)
    }

    @Test
    fun `the service goes foreground for the pending start, then the stop action stops only its own start id`() {
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(app, DaemonKeepAliveService::class.java)).create()
        try {
            controller.startCommand(0, 1)
            val stopIntent = Intent(app, DaemonKeepAliveService::class.java).setAction("com.baba.callvault.KEEP_ALIVE_STOP")
            controller.withIntent(stopIntent).startCommand(0, 2)

            val shadow = shadowOf(controller.get())
            assertNotNull("startForeground was reached for the start that owed it", shadow.lastForegroundNotification)
            assertTrue("the stop action stops the service", shadow.isStoppedBySelf)
            // stopSelfResult(startId): Android keeps the service when a later start is already queued (stopSelfResult semantics).
            assertEquals(2, shadow.stopSelfResultId)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `a stop sent while running is a stop action and the start tracking is settled by onStartCommand`() {
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(app, DaemonKeepAliveService::class.java)).create()
        try {
            assertTrue(DaemonKeepAliveService.startOnce(app, retryAttempt = 0, fromSwitch = true))
            controller.startCommand(0, 1)
            assertFalse("the start was delivered: nothing is owed any more", KeepAliveStop.foregroundStartOwed())
            shadowOf(app).clearStartedServices()

            DaemonKeepAliveService.stop(app)

            assertNull(shadowOf(app).nextStoppedService)
            assertEquals("com.baba.callvault.KEEP_ALIVE_STOP", shadowOf(app).nextStartedService?.action)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `a start handled before the queued stop goes foreground but arms nothing (review r2 HIGH 1)`() {
        // The restore's order: completeSwitch's start (id 1), then stop() clears the relaunch hook and queues the stop (id 2).
        // Start 1 must not put the hook back: a late target's binder death in between would relaunch the wrong host.
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(app, DaemonKeepAliveService::class.java)).create()
        try {
            assertTrue(DaemonKeepAliveService.startOnce(app, retryAttempt = 0, fromSwitch = true))
            DaemonKeepAliveService.stop(app)
            assertNull(com.baba.callvault.server.RecorderConnection.onDeath)

            controller.startCommand(0, 1)

            assertNotNull("start 1 still owed startForeground and had it", shadowOf(controller.get()).lastForegroundNotification)
            assertNull("start 1 re-armed the relaunch hook that stop() cleared", com.baba.callvault.server.RecorderConnection.onDeath)
            assertNull("start 1 re-armed the on-connected hook", com.baba.callvault.server.RecorderConnection.onConnected)
            assertFalse("start 1 is no longer owed", KeepAliveStop.foregroundStartOwed())

            controller.withIntent(Intent(app, DaemonKeepAliveService::class.java).setAction(KeepAliveStop.ACTION_STOP)).startCommand(0, 2)
            assertEquals(2, shadowOf(controller.get()).stopSelfResultId)

            // A start sent after the stop was handled runs normally again.
            controller.withIntent(Intent(app, DaemonKeepAliveService::class.java)).startCommand(0, 3)
            assertNotNull("a start after the stop arms the hook as before", com.baba.callvault.server.RecorderConnection.onDeath)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `a second stop after the service has stopped itself creates nothing (review r2 LOW 4)`() {
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(app, DaemonKeepAliveService::class.java)).create()
        try {
            controller.startCommand(0, 1)
            DaemonKeepAliveService.stop(app)
            controller.withIntent(Intent(app, DaemonKeepAliveService::class.java).setAction(KeepAliveStop.ACTION_STOP)).startCommand(0, 2)
            assertTrue(shadowOf(controller.get()).isStoppedBySelf)
            shadowOf(app).clearStartedServices()

            // onDestroy has not run yet (isRunning still true): RecorderBackend.kt:850 stops a second time here.
            DaemonKeepAliveService.stop(app)

            assertNull("no instance may be created just to be stopped", shadowOf(app).nextStartedService)
            assertEquals(DaemonKeepAliveService::class.java.name, shadowOf(app).nextStoppedService?.component?.className)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `the service never stops itself without its start id`() {
        // Sample that must trip this: the old START_FOREGROUND_FAILED path's bare `stopSelf()`, which brings down a later start
        // that still owes startForeground.
        val text = listOf("app/src/main/java", "src/main/java")
            .map { File("$it/com/baba/callvault/services/recording/DaemonKeepAliveService.kt") }.first { it.exists() }.readText()
        val code = text.lines().map { it.substringBefore("//") }
        val bare = code.withIndex().filter { Regex("""\bstopSelf\(\s*\)""").containsMatchIn(it.value) }.map { it.index + 1 }
        assertTrue("bare stopSelf() at lines $bare", bare.isEmpty())
    }
}
