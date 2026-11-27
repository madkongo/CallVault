/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.services.boot.BootAlertPolicy
import com.baba.callvault.services.boot.DeferredBootAlert
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * G07-B r2b N3 through the keep-alive's real tick: a held-back boot alert that falls due while the diagnosis worker is already
 * stopped (the service tearing down) is put back, not consumed, and nothing is posted from the main thread.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HeldBootAlertTeardownWiringTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        AppPreferences(context).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.SHIZUKU) // no ADB relaunch work in the tick
        DeferredBootAlert.shared.cancel()
        RecorderDownState.resetForTest()
    }

    @After
    fun tearDown() {
        DeferredBootAlert.shared.cancel()
        RecorderDownState.resetForTest()
        runCatching { WorkManager.getInstance(context).cancelAllWork() }
        KeepAliveStartLog.drainForTest()
    }

    @Test
    fun `a held boot alert due while the worker is stopped is put back and not posted`() {
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(context, DaemonKeepAliveService::class.java))
        try {
            val service = controller.create().startCommand(0, 1).get()
            shadowOf(Looper.getMainLooper()).idle()
            val worker = DaemonKeepAliveService::class.java.getDeclaredField("downDiagnosisThread").apply { isAccessible = true }.get(service)
            worker.javaClass.getMethod("stop").invoke(worker) // the teardown window: the worker is gone, the tick still runs
            DeferredBootAlert.shared.defer(SystemClock.elapsedRealtime() - BootAlertPolicy.BOOT_GRACE_MS - 1)

            val tick = DaemonKeepAliveService::class.java.getDeclaredField("watchdog").apply { isAccessible = true }.get(service) as Runnable
            tick.run()

            assertTrue("the owed alert must be put back, not consumed", DeferredBootAlert.shared.isDeferred)
            assertNull(shadowOf(context.getSystemService(android.app.NotificationManager::class.java)).getNotification(4716))
        } finally {
            controller.destroy()
        }
    }
}
