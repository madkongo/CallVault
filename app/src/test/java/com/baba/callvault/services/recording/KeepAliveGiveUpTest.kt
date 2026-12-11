/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.services.recording.KeepAliveGiveUp.Decision
import com.baba.callvault.services.recording.KeepAliveGiveUp.Memory
import com.baba.callvault.testing.IsolatedWorkManagerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * N2-124 (design §2.2): once a retry was refused with no exemption at all (no battery exemption, no overlay), the next process
 * starts of the same boot and exemption state do not queue a new refused chain (was a wake every ~3 min, ≈ 480 a day). A new
 * boot, a changed exemption or any successful start brings today's behaviour back; anything unreadable keeps it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepAliveGiveUpTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    private class Refusing(base: Context) : ContextWrapper(base) {
        override fun startForegroundService(service: Intent?): android.content.ComponentName? =
            throw IllegalStateException("startForegroundService() not allowed due to mAllowStartForeground false")
    }

    @Before
    fun setUp() {
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        KeepAliveStartLog.forgetForTest()
        KeepAliveGiveUp.forgetForTest()
        AppPreferences(context).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.STANDALONE)
        AppPreferences(context).setAdbPaired(true)
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
        context.getSharedPreferences("cv_keepalive_giveup", Context.MODE_PRIVATE).edit().clear().commit()
        java.io.File(context.filesDir, "usb_debugging_events.txt").delete()
    }

    @After
    fun tearDown() { KeepAliveStartLog.drainForTest() }

    private fun drain(): String { KeepAliveStartLog.drainForTest(); return UsbDebuggingEvents.readForReport(context).orEmpty() }

    private fun chain(): List<WorkInfo.State> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork("keep-alive-retry").get().map { it.state }

    private fun refusedRetry(attempt: Int = 1) {
        TestListenableWorkerBuilder<KeepAliveRetry.KeepAliveRetryWorker>(Refusing(context))
            .setInputData(Data.Builder().putInt(KeepAliveRetry.KEY_ATTEMPT, attempt).build()).build().doWork()
    }

    private fun clearChain() { WorkManager.getInstance(context).cancelUniqueWork("keep-alive-retry").result.get(); WorkManager.getInstance(context).pruneWork().result.get() }

    // ---- the table (pure) ----

    private val k = "b=false;o=false"

    @Test
    fun `decision table rows`() {
        assertEquals(Decision.QUEUE, KeepAliveGiveUp.decide(Result.success(null), 7, k))
        assertEquals(Decision.SKIP, KeepAliveGiveUp.decide(Result.success(Memory(7, k)), 7, k))
        assertEquals(Decision.DROP_NEW_EXEMPTION, KeepAliveGiveUp.decide(Result.success(Memory(7, k)), 7, "b=true;o=false"))
        assertEquals(Decision.DROP_NEW_BOOT, KeepAliveGiveUp.decide(Result.success(Memory(7, k)), 8, k))
        assertEquals(Decision.QUEUE_BOOT_UNREADABLE, KeepAliveGiveUp.decide(Result.success(Memory(7, k)), -1, k))
        assertEquals(Decision.QUEUE_PREFS_UNREADABLE, KeepAliveGiveUp.decide(Result.failure(IllegalStateException()), 7, k))
    }

    @Test
    fun `remembered only for a refusal with no exemption of any kind and a known boot`() {
        assertTrue(KeepAliveGiveUp.shouldRemember(7, battery = false, overlay = false))
        assertTrue(KeepAliveGiveUp.shouldRemember(7, battery = false, overlay = null))
        assertEquals(false, KeepAliveGiveUp.shouldRemember(7, battery = null, overlay = false))
        assertEquals(false, KeepAliveGiveUp.shouldRemember(7, battery = true, overlay = false))
        assertEquals(false, KeepAliveGiveUp.shouldRemember(7, battery = false, overlay = true))
        assertEquals(false, KeepAliveGiveUp.shouldRemember(-1, battery = false, overlay = false))
    }

    // ---- through the real retry worker and app start ----

    @Test
    fun `after a refused retry without any exemption the next app start queues no chain`() {
        refusedRetry()
        drain()
        clearChain()
        DaemonKeepAliveService.startAtAppStart(Refusing(context))
        val t = drain()
        assertEquals(emptyList<WorkInfo.State>(), chain())
        assertTrue(t, t.contains("retry chain not re-armed: refused without any exemption earlier this boot"))
    }

    @Test
    fun `the not-re-armed line is written once per process`() {
        refusedRetry(); drain(); clearChain()
        repeat(3) { DaemonKeepAliveService.startAtAppStart(Refusing(context)) }
        assertEquals(1, Regex("retry chain not re-armed").findAll(drain()).count())
    }

    @Test
    fun `a new boot queues the chain again`() {
        refusedRetry(); drain(); clearChain()
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 8)
        DaemonKeepAliveService.startAtAppStart(Refusing(context))
        drain()
        assertEquals(listOf(WorkInfo.State.ENQUEUED), chain())
    }

    @Test
    fun `granting the battery exemption queues the chain again`() {
        refusedRetry(); drain(); clearChain()
        shadowOf(context.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(context.packageName, true)
        DaemonKeepAliveService.startAtAppStart(Refusing(context))
        drain()
        assertEquals(listOf(WorkInfo.State.ENQUEUED), chain())
    }

    @Test
    fun `a refused retry on an exempt phone is not remembered`() {
        shadowOf(context.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(context.packageName, true)
        refusedRetry(); drain(); clearChain()
        DaemonKeepAliveService.startAtAppStart(Refusing(context))
        drain()
        assertEquals(listOf(WorkInfo.State.ENQUEUED), chain())
    }

    @Test
    fun `an unreadable boot count queues the chain and says so`() {
        refusedRetry(); drain(); clearChain()
        Settings.Global.putString(context.contentResolver, Settings.Global.BOOT_COUNT, "not a number")
        DaemonKeepAliveService.startAtAppStart(Refusing(context))
        val t = drain()
        assertEquals(listOf(WorkInfo.State.ENQUEUED), chain())
        assertTrue(t, t.contains("boot count unreadable"))
    }

    @Test
    fun `a successful keep-alive start drops the memory`() {
        refusedRetry(); drain()
        assertTrue(context.getSharedPreferences("cv_keepalive_giveup", Context.MODE_PRIVATE).contains("boot_count"))
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(context, DaemonKeepAliveService::class.java))
        try {
            controller.create().startCommand(0, 1)
            drain()
        } finally {
            controller.destroy()
        }
        assertNull(context.getSharedPreferences("cv_keepalive_giveup", Context.MODE_PRIVATE).all["boot_count"])
    }

    @Test
    fun `the chain's own re-queue is unchanged and still bounded`() {
        refusedRetry(attempt = 2)
        drain()
        assertEquals(listOf(WorkInfo.State.ENQUEUED), chain())
    }
}
