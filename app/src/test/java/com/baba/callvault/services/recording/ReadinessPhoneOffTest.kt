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
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingState
import com.baba.callvault.integrations.adb.WifiState
import com.baba.callvault.server.ShizukuRecorderHealth
import com.baba.callvault.server.ShizukuStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * G08-A1 (design W3-G08 §2.2): the lost Phone permission is a READY-variant in both modes. Mic off still comes first, and a recorder
 * that is down keeps its own cause (the phone permission is then told only by the risk notice, L3).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReadinessPhoneOffTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val none = ShizukuRecorderHealth.Counts(bindTimeouts = 0, deathsAfterBind = 0)

    private fun standalone(ready: Boolean, phoneOff: Boolean, micOff: Boolean = false, offlineOn: Boolean = false, usbOn: Boolean = true) =
        ReadinessNotice.of(
            ready, false, if (usbOn) UsbDebuggingState.ON else UsbDebuggingState.OFF, false, WifiState.CONNECTED, false, true, false, false,
            offlineOn, micOff = micOff, phonePermissionOff = phoneOff,
        )

    private fun shizuku(ready: Boolean, phoneOff: Boolean, micOff: Boolean = false) =
        ReadinessNotice.ofShizuku(ready, micOff, phoneOff, false, ShizukuStatus.READY, none, false, false)

    @Test fun `standalone ready with the phone permission off says so`() =
        assertEquals(ReadinessNotice.PHONE_PERMISSION_OFF, standalone(ready = true, phoneOff = true))

    @Test fun `shizuku ready with the phone permission off says so`() =
        assertEquals(ReadinessNotice.PHONE_PERMISSION_OFF, shizuku(ready = true, phoneOff = true))

    @Test fun `the microphone toggle outranks the phone permission in both modes`() {
        assertEquals(ReadinessNotice.MIC_OFF, standalone(ready = true, phoneOff = true, micOff = true))
        assertEquals(ReadinessNotice.MIC_OFF, shizuku(ready = true, phoneOff = true, micOff = true))
    }

    @Test fun `the phone permission outranks the paused off-Wi-Fi notice`() =
        assertEquals(ReadinessNotice.PHONE_PERMISSION_OFF, standalone(ready = true, phoneOff = true, offlineOn = true, usbOn = false))

    @Test fun `a recorder that is down keeps its own notice`() {
        assertNotEquals(ReadinessNotice.PHONE_PERMISSION_OFF, standalone(ready = false, phoneOff = true))
        assertNotEquals(ReadinessNotice.PHONE_PERMISSION_OFF, shizuku(ready = false, phoneOff = true))
    }

    @Test fun `ready with the permission on is still ready`() {
        assertEquals(ReadinessNotice.READY, standalone(ready = true, phoneOff = false))
        assertEquals(ReadinessNotice.READY, shizuku(ready = true, phoneOff = false))
    }

    @Test fun `the title is the phone-calls sentence, never the generic down title`() {
        assertEquals(R.string.notif_readiness_phone_off_title, ReadinessNoticeText.title(ReadinessNotice.PHONE_PERMISSION_OFF))
        assertEquals(R.string.notif_readiness_phone_off_text, ReadinessNoticeText.text(ReadinessNotice.PHONE_PERMISSION_OFF))
    }

    // The real reader the notification, Home and the keep-alive all call: real prefs, the platform's own permission answer.

    private fun arrange(mode: PrivilegedMode, granted: Boolean) {
        val prefs = AppPreferences(context)
        prefs.setPrivilegedMode(mode)
        prefs.setWizardCompleted(true)
        prefs.setCarrierRecordingEnabled(true)
        prefs.setRecordingState(RecordingState.ACTIVE)
        val app = shadowOf(context as Application)
        if (granted) app.grantPermissions(Manifest.permission.READ_PHONE_STATE) else app.denyPermissions(Manifest.permission.READ_PHONE_STATE)
    }

    @Test fun `current reads the lost permission in standalone mode`() {
        arrange(PrivilegedMode.STANDALONE, granted = false)
        assertEquals(ReadinessNotice.PHONE_PERMISSION_OFF, ReadinessNoticeText.current(context, ready = true))
    }

    @Test fun `current reads the lost permission in Shizuku mode`() {
        arrange(PrivilegedMode.SHIZUKU, granted = false)
        assertEquals(ReadinessNotice.PHONE_PERMISSION_OFF, ReadinessNoticeText.current(context, ready = true))
    }

    @Test fun `current stays ready when the permission is held`() {
        arrange(PrivilegedMode.STANDALONE, granted = true)
        assertEquals(ReadinessNotice.READY, ReadinessNoticeText.current(context, ready = true))
    }

    @Test fun `current with the recorder down does not name the permission`() {
        arrange(PrivilegedMode.STANDALONE, granted = false)
        assertNotEquals(ReadinessNotice.PHONE_PERMISSION_OFF, ReadinessNoticeText.current(context, ready = false))
    }
}
