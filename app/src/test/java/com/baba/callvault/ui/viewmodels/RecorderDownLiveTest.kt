/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.ui.viewmodels

import android.app.Application
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.DownSource
import com.baba.callvault.services.recording.ReadinessNotice
import com.baba.callvault.services.recording.RecorderDownState
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** G07-B r2 (M1, L1, L2): an open Home follows the recorder-down alert, the alert never outlives a connected recorder, and a restart keeps it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderDownLiveTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm get() = app.getSystemService(NotificationManager::class.java)
    private val fakeService: IRecorderService = Proxy.newProxyInstance(
        IRecorderService::class.java.classLoader, arrayOf(IRecorderService::class.java),
    ) { _, _, _ -> null } as IRecorderService

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(nm).setNotificationsEnabled(true)
        nm.cancelAll()
        RecorderDownState.resetForTest()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AppPreferences(app).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        java.io.File(app.filesDir, "usb_debugging_events.txt").delete()
    }

    @After
    fun tearDown() {
        RecorderDownState.resetForTest()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
    }

    @Test
    fun `the down alert going up or down recomputes an open Home with no resume`() = runTest(UnconfinedTestDispatcher()) {
        fun status() = HomeViewModel.statusForNotice(ReadinessNotice.STARTING, recorderDownAlerted = RecorderDownState.alerted)
        var shown = status()
        val job = launch {
            ReadinessRecompute.triggers(flowOf(false), emptyFlow(), downAlert = RecorderDownState.alertedFlow).collect { shown = status() }
        }
        assertNull(shown)

        RecorderDownState.alerted = true
        assertEquals(HomeViewModel.HomeStatus.RECORDER_DOWN, shown)

        RecorderDownState.alerted = false
        assertNull(shown)
        job.cancel()
    }

    @Test
    fun `Home subscribes to the down alert`() {
        val src = java.io.File("src/main/java/com/baba/callvault/ui/viewmodels/HomeViewModel.kt").readText()
        val call = src.substring(src.indexOf("ReadinessRecompute.triggers(")).substringBefore(".collect")
        assertTrue(call, call.contains("RecorderDownState.alertedFlow"))
    }

    @Test
    fun `a recorder that connected while the alert was being posted takes it down again`() {
        RecorderConnection.onBinderReceived(fakeService)

        SilentFailureNotifier.warnRecorderDownNow(app, DownSource.SHIZUKU_NO_BIND)

        assertNull(shadowOf(nm).getNotification(4716))
        assertFalse(RecorderDownState.alerted)
        val log = UsbDebuggingEvents.readForReport(app).orEmpty()
        assertTrue(log, log.contains("recorder-down alert CLEARED source=SHIZUKU_NO_BIND reason=the recorder connected"))
    }

    @Test
    fun `a standing alert is remembered after a process restart, and none is not invented`() {
        RecorderDownState.seedFromActiveNotifications(app)
        assertFalse(RecorderDownState.alerted)

        SilentFailureNotifier.warnRecorderDownNow(app, DownSource.BOOT)
        RecorderDownState.resetForTest() // a new process: the state starts false while 4716 is still on screen

        RecorderDownState.seedFromActiveNotifications(app)

        assertTrue(RecorderDownState.alerted)
    }
}
