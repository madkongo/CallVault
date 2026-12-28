/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.testing.IsolatedWorkManagerRule
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.verifyOrder
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * Sweep H2 (G07-B): the Ask-me prompt outlives a killed process, so its Record tap can be what starts the keep-alive. The tap
 * used to reach a detector that had not started (startNow ran before sync), whose answer was Ignore, logged to the debug log
 * only, and the prompt was cancelled: the user's Record request for an app call was lost.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipRecordTapColdStartTest {

    @get:org.junit.Rule
    val judgeState = VoipJudgeStateRule()

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm get() = context.getSystemService(NotificationManager::class.java)

    @Before
    fun setUp() {
        VoipJudgeHistory.forgetForTest()   // the judge history is process-wide: a test starts with none
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        AppPreferences(context).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.STANDALONE)
        nm.cancelAll()
        java.io.File(context.filesDir, "usb_debugging_events.txt").delete()
    }

    @After
    fun tearDown() {
        DaemonKeepAliveService.voipDetectorFactoryForTest = null
        KeepAliveStartLog.drainForTest()
        unmockkAll()
    }

    @Test
    fun `a Record tap that starts the keep-alive starts the detector before it asks it to record`() {
        val detector = mockk<VoipCallDetector>(relaxed = true)
        DaemonKeepAliveService.voipDetectorFactoryForTest = { detector }
        val tap = Intent(context, DaemonKeepAliveService::class.java).setAction(DaemonKeepAliveService.ACTION_VOIP_RECORD_NOW)
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, tap)
        try {
            controller.create().startCommand(0, 1)

            // r2b N4: the tap goes to the detector as one step, which starts detection with the tap already known
            // (its order against sync() is pinned on the real detector in VoipHeldRecordTapTest).
            io.mockk.verify(exactly = 1) { detector.onRecordTap() }
            io.mockk.verify(exactly = 0) { detector.startNow() }
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `a Record tap a detector that is not watching cannot act on is written always-on and the prompt stays`() {
        AppPreferences(context).setVoipRecordingEnabled(false) // detection off: start() registers nothing
        VoipRecordPrompt.show(context, null)
        assertNotNull(shadowOf(nm).getNotification(VoipRecordPrompt.NOTIFICATION_ID))
        val detector = VoipCallDetector(context)
        try {
            detector.sync()

            detector.startNow()

            val log = UsbDebuggingEvents.readForReport(context).orEmpty()
            assertTrue("the lost tap must reach the always-on log: $log", log.contains("Record tapped while app-call detection was not running"))
            assertNotNull("the prompt is the user's only way to ask again", shadowOf(nm).getNotification(VoipRecordPrompt.NOTIFICATION_ID))
        } finally {
            detector.destroy()
        }
    }

    @Test
    fun `a Record tap with detection running and no call up still cancels the prompt and writes no lost-tap line`() {
        AppPreferences(context).setVoipRecordingEnabled(true)
        VoipRecordPrompt.show(context, null)
        val detector = VoipCallDetector(context)
        try {
            detector.sync()

            detector.startNow()

            assertNull(shadowOf(nm).getNotification(VoipRecordPrompt.NOTIFICATION_ID))
            assertFalse(UsbDebuggingEvents.readForReport(context).orEmpty().contains("Record tapped while app-call detection was not running"))
        } finally {
            detector.destroy()
        }
    }
}
