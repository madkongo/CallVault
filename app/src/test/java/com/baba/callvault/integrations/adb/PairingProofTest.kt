/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.integrations.adb

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * G04-C (#399, N2-102, N2-130, #405 root): `pair()` returning true is a claim, a refusal counts only against a proven pairing and only
 * with no recorder connected, a recorder binder wipes the count, and the pairing notice (4712) goes when it has no use.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PairingProofTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `a refusal counts only against a proven pairing with no recorder connected`() {
        assertEquals(PairingProof.RefusalVerdict.COUNT, PairingProof.judgeRefusal(provenPaired = true, recorderConnected = false))
        assertEquals(PairingProof.RefusalVerdict.NOT_PAIRED_YET, PairingProof.judgeRefusal(provenPaired = false, recorderConnected = false))
        assertEquals(PairingProof.RefusalVerdict.NOT_PAIRED_YET, PairingProof.judgeRefusal(provenPaired = false, recorderConnected = true))
        assertEquals(PairingProof.RefusalVerdict.RECORDER_CONNECTED, PairingProof.judgeRefusal(provenPaired = true, recorderConnected = true))
    }

    @Test
    fun `pair returning true is unproven until a connect sets the flag`() {
        val prefs = AppPreferences(context)
        PairingProof.noteClaimed(context)
        assertTrue(prefs.isAdbPairedUnproven())
        assertFalse("the claim alone never sets the paired flag", prefs.isAdbPaired())
        prefs.setAdbPaired(true) // every connect site does this after a connect that worked
        assertFalse(prefs.isAdbPairedUnproven())
        assertTrue(prefs.isAdbPaired())
    }

    @Test
    fun `refusals before the pairing is proven are not counted, through the real write`() {
        val prefs = AppPreferences(context)
        prefs.setAdbPaired(false)
        prefs.setPairingRefusals(0)
        repeat(5) { PairingProof.recordRefusal(context, recorderConnected = false) }
        assertEquals(0, prefs.getPairingRefusals())
        assertFalse(PairingLoss.isLost(context))
    }

    @Test
    fun `refusals against a proven pairing count to lost, and a side connect with a recorder up does not`() {
        val prefs = AppPreferences(context)
        prefs.setAdbPaired(true)
        prefs.setPairingRefusals(0)
        repeat(5) { PairingProof.recordRefusal(context, recorderConnected = true) }
        assertEquals(0, prefs.getPairingRefusals())
        repeat(PairingLoss.REFUSALS_BEFORE_LOST) { PairingProof.recordRefusal(context, recorderConnected = false) }
        assertTrue(PairingLoss.isLost(context))
    }

    @Test
    fun `a recorder binder arriving wipes the count and the lost state`() {
        val prefs = AppPreferences(context)
        prefs.setAdbPaired(true)
        prefs.setPairingRefusals(PairingLoss.REFUSALS_BEFORE_LOST)
        assertTrue(PairingLoss.isLost(context))
        PairingProof.onRecorderBinderArrived(context)
        assertEquals(0, prefs.getPairingRefusals())
        assertFalse(PairingLoss.isLost(context))
    }

    @Test
    fun `a binder before the app context is attached changes nothing and does not throw`() {
        val prefs = AppPreferences(context)
        prefs.setPairingRefusals(2)
        PairingProof.onRecorderBinderArrived(null)
        assertEquals(2, prefs.getPairingRefusals())
    }

    @Test
    fun `the pairing notice is cancelled when the service is not running, and left alone while it is`() {
        val nm = context.getSystemService(NotificationManager::class.java)
        val notification = android.app.Notification.Builder(context, "t").setSmallIcon(android.R.drawable.ic_dialog_info).build()
        nm.createNotificationChannel(android.app.NotificationChannel("t", "t", NotificationManager.IMPORTANCE_LOW))
        nm.notify(AdbPairingService.NOTIFICATION_ID, notification)
        AdbPairingService.active = true
        try {
            PairingProof.cancelPairingNotice(context)
            assertEquals("kept while the service runs", 1, shadowOf(nm).allNotifications.size)
        } finally {
            AdbPairingService.active = false
        }
        PairingProof.cancelPairingNotice(context)
        assertEquals(0, shadowOf(nm).allNotifications.size)
    }
}
