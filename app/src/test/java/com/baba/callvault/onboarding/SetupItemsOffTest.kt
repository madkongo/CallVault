/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.onboarding

import android.Manifest
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * G08-A1 (design W3-G08 §2.1, table T1): which setup items are off after setup, read by ONE code path. A stopped app is left alone, an
 * unreadable input says nothing, and a deliberate switch-off of phone calls is not second-guessed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SetupItemsOffTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val on = RecordingState.ACTIVE

    @Before
    fun fresh() = SetupItemsOff.forgetForTest()

    private fun judge(
        setupDone: Boolean? = true, calls: Boolean? = true, recording: RecordingState? = on,
        phone: Boolean? = true, callLog: Boolean? = true, contacts: Boolean? = true,
    ) = SetupItemsOff.judge(setupDone, calls, recording) { item ->
        when (item) { SetupItem.PHONE -> phone; SetupItem.CALL_LOG -> callLog; SetupItem.CONTACTS -> contacts }
    }

    @Test fun `setup flag unreadable gives no reading at all`() = assertNull(judge(setupDone = null, phone = false))

    @Test fun `setup not done lists nothing off`() =
        assertEquals(SetupItemsOff.Reading(false, emptyList()), judge(setupDone = false, phone = false, callLog = false, contacts = false))

    @Test fun `phone calls on and recording active and phone denied is off`() = assertEquals(true, judge(phone = false)?.phoneOff)

    @Test fun `phone granted is not off`() = assertEquals(false, judge(phone = true)?.phoneOff)

    @Test fun `a stopped app is left alone`() = assertEquals(false, judge(recording = RecordingState.STOPPED, phone = false)?.phoneOff)

    @Test fun `phone calls switched off is not off`() = assertEquals(false, judge(calls = false, phone = false)?.phoneOff)

    @Test fun `unreadable phone calls switch gives an unknown phone state`() = assertNull(judge(calls = null, phone = false)?.phoneOff)

    @Test fun `unreadable recording state gives an unknown phone state`() = assertNull(judge(recording = null, phone = false)?.phoneOff)

    @Test fun `an unreadable phone grant gives an unknown phone state`() = assertNull(judge(phone = null)?.phoneOff)

    @Test fun `call log denied with phone calls on is optional off even when stopped`() {
        assertEquals(listOf(SetupItem.CALL_LOG), judge(callLog = false)?.optionalOff)
        assertEquals(listOf(SetupItem.CALL_LOG), judge(recording = RecordingState.STOPPED, callLog = false)?.optionalOff)
    }

    @Test fun `call log is not listed when phone calls are off or unreadable`() {
        assertEquals(emptyList<SetupItem>(), judge(calls = false, callLog = false)?.optionalOff)
        assertEquals(emptyList<SetupItem>(), judge(calls = null, callLog = false)?.optionalOff)
    }

    @Test fun `contacts denied is listed whatever phone calls do`() {
        assertEquals(listOf(SetupItem.CONTACTS), judge(contacts = false)?.optionalOff)
        assertEquals(listOf(SetupItem.CONTACTS), judge(calls = false, contacts = false)?.optionalOff)
        assertEquals(listOf(SetupItem.CONTACTS), judge(calls = null, recording = null, contacts = false)?.optionalOff)
    }

    @Test fun `an unreadable optional grant leaves that item out`() {
        assertEquals(emptyList<SetupItem>(), judge(callLog = null, contacts = null)?.optionalOff)
    }

    @Test fun `both optional items come in a fixed order`() =
        assertEquals(listOf(SetupItem.CALL_LOG, SetupItem.CONTACTS), judge(callLog = false, contacts = false)?.optionalOff)

    @Test fun `only the phone permission is required`() =
        assertEquals(listOf(SetupItem.PHONE), SetupItem.entries.filter { it.required })

    // The real wiring: real preferences and the platform's own answer, through the one reader that 4720, Home and the profile all call.

    private fun setUp(wizard: Boolean = true, calls: Boolean = true, state: RecordingState = on) {
        val prefs = AppPreferences(context)
        prefs.setWizardCompleted(wizard)
        prefs.setCarrierRecordingEnabled(calls)
        prefs.setRecordingState(state)
    }

    @Test fun `real prefs and a denied phone permission read as off`() {
        setUp()
        shadowOf(context as android.app.Application).denyPermissions(Manifest.permission.READ_PHONE_STATE)
        assertEquals(true, SetupItemsOff.required(context))
    }

    @Test fun `real prefs and a granted phone permission read as not off`() {
        setUp()
        shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.READ_PHONE_STATE)
        assertEquals(false, SetupItemsOff.required(context))
    }

    @Test fun `real prefs with the app stopped read as not off even when denied`() {
        setUp(state = RecordingState.STOPPED)
        shadowOf(context as android.app.Application).denyPermissions(Manifest.permission.READ_PHONE_STATE)
        assertEquals(false, SetupItemsOff.required(context))
    }

    @Test fun `real prefs report the optional items through optional`() {
        setUp()
        shadowOf(context as android.app.Application).run {
            grantPermissions(Manifest.permission.READ_PHONE_STATE)
            denyPermissions(Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_CONTACTS)
        }
        assertEquals(listOf(SetupItem.CALL_LOG, SetupItem.CONTACTS), SetupItemsOff.optional(context))
    }

    private class Throwing(private val failOn: SetupItem?, private val failEverything: Boolean = false) : SetupItemsOff.Source {
        override fun setupDone() = if (failEverything) throw IllegalStateException("secret-path /sdcard/x") else true
        override fun phoneCallsOn() = true
        override fun recording() = RecordingState.ACTIVE
        override fun granted(item: SetupItem): Boolean = if (item == failOn) throw SecurityException("secret-name Dana") else false
    }

    private fun told(): Int = UsbDebuggingEvents.readForReport(context).orEmpty().split("setup items:").size - 1

    @Test fun `a throwing read is unknown for that item only and is told once per process`() {
        val before = told()
        val first = SetupItemsOff.read(context, Throwing(SetupItem.PHONE))
        assertNull(first?.phoneOff)
        assertEquals(listOf(SetupItem.CALL_LOG, SetupItem.CONTACTS), first?.optionalOff)
        SetupItemsOff.read(context, Throwing(SetupItem.PHONE))
        assertEquals("one line per item and process", before + 1, told())
        val log = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(log, !log.contains("secret-name") && !log.contains("Dana") && !log.contains("secret-path"))
    }

    @Test fun `a throwing optional read leaves that item out and the others stay`() {
        val r = SetupItemsOff.read(context, Throwing(SetupItem.CALL_LOG))
        assertEquals("the phone item is read on its own: denied here", true, r?.phoneOff)
        assertEquals(listOf(SetupItem.CONTACTS), r?.optionalOff)
    }

    @Test fun `a throwing setup flag read gives no reading`() = assertNull(SetupItemsOff.read(context, Throwing(null, failEverything = true)))

    // G08-B: the proven-granted optional items, which the Home card needs to clear a dismissal (design W3-G08 §3.3, T12).
    @Test fun `granted optional items are listed as granted, unreadable and unasked ones are in neither list`() {
        assertEquals(setOf(SetupItem.CALL_LOG, SetupItem.CONTACTS), judge()?.optionalGranted)
        assertEquals(setOf(SetupItem.CONTACTS), judge(callLog = null)?.optionalGranted)
        assertEquals(setOf(SetupItem.CONTACTS), judge(calls = false)?.optionalGranted)
        assertEquals(emptySet<SetupItem>(), judge(callLog = false, contacts = false)?.optionalGranted)
        assertEquals(emptySet<SetupItem>(), judge(setupDone = false)?.optionalGranted)
    }
}
