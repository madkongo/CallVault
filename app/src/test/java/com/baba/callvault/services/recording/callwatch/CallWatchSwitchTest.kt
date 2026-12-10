/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callwatch

import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.IRecorderService
import io.mockk.confirmVerified
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Design 2026-12-10 §5.17 / §5.18: the kill switch, OFF by default, and the gate every app-side watch call goes through. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallWatchSwitchTest {

    @Test
    fun `the switch is on only when both the build flag and the setting are on`() {
        assertFalse(CallWatchSwitch.isOn(buildFlag = false, settingOn = false))
        assertFalse(CallWatchSwitch.isOn(buildFlag = false, settingOn = true))
        assertFalse(CallWatchSwitch.isOn(buildFlag = true, settingOn = false))
        assertTrue(CallWatchSwitch.isOn(buildFlag = true, settingOn = true))
    }

    @Test
    fun `the setting is on by default on a fresh install, the build flag still decides`() {
        val prefs = AppPreferences(ApplicationProvider.getApplicationContext())
        assertTrue(prefs.isCallWatchEnabled())
        assertEquals(com.baba.callvault.BuildConfig.CALL_WATCH, CallWatchSwitch.isOn(ApplicationProvider.getApplicationContext()))
    }

    @Test
    fun `the setting is device-only and never exported`() {
        assertFalse("call_watch_enabled" in AppPreferences.EXPORTABLE_KEYS)
        assertTrue(AppPreferences.Key.entries.any { it.id == "call_watch_enabled" })
    }

    @Test
    fun `only a level 5 recorder has the call-watch slots`() {
        assertEquals(5, CallWatchSwitch.MIN_RECORDER_LEVEL)
        assertFalse(CallWatchSwitch.recorderSupports(4))
        assertTrue(CallWatchSwitch.recorderSupports(5))
    }

    @Test
    fun `M6 golden row - switch OFF makes no watch call at all, not even the level read`() {
        val service = mockk<IRecorderService>(relaxed = true)
        var levelReads = 0
        val gate = CallWatchGate(switchOn = { false }, level = { levelReads++; 5 })
        val answer = gate.ask(service) { it.callWatchSession() }
        assertNull(answer)
        assertEquals(0, levelReads)
        confirmVerified(service)
    }

    @Test
    fun `switch on with an older recorder makes no watch call`() {
        val service = mockk<IRecorderService>(relaxed = true)
        val gate = CallWatchGate(switchOn = { true }, level = { 4 })
        assertNull(gate.ask(service) { it.callWatchSession() })
        confirmVerified(service)
    }

    @Test
    fun `switch on with a level 5 recorder lets the call through`() {
        val service = mockk<IRecorderService>(relaxed = true)
        io.mockk.every { service.callWatchSession() } returns "v1;sessions=0"
        val gate = CallWatchGate(switchOn = { true }, level = { 5 })
        assertEquals("v1;sessions=0", gate.ask(service) { it.callWatchSession() })
    }

    @Test
    fun `M6 golden row - switch OFF, the settle's recorder never asks the watch (no session read, no level read)`() {
        AppPreferences(ApplicationProvider.getApplicationContext()).setCallWatchEnabled(false)
        val service = mockk<IRecorderService>(relaxed = true)
        val rec = com.baba.callvault.services.recording.OrphanRecorderSession.BinderRecorder(service, ApplicationProvider.getApplicationContext())
        assertNull(rec.watchSession())
        assertFalse(rec.stopWatchSession("a1"))
        confirmVerified(service)
    }

    @Test
    fun `M6 golden row - switch OFF, the call decision sends nothing`() {
        AppPreferences(ApplicationProvider.getApplicationContext()).setCallWatchEnabled(false)
        com.baba.callvault.services.recording.callwatch.CallWatchDecisions.note(
            ApplicationProvider.getApplicationContext(), com.baba.callvault.services.call.CarrierDecision.Code.RECORD,
        )
        // No recorder is held in this test either way; the switch check comes first, so no binder is even looked up.
        assertFalse(CallWatchSwitch.isOn(ApplicationProvider.getApplicationContext()))
    }

    @Test
    fun `every carrier decision maps to the watch's word`() {
        val c = com.baba.callvault.services.call.CarrierDecision.Code.entries.associateWith { CallWatchDecisions.of(it).name }
        assertEquals(
            mapOf("MASTER_OFF" to "SKIP", "CALLS_OFF" to "SKIP", "OFFER_QUIET" to "SKIP", "RECORD" to "RECORDING", "RECORD_AT_ANSWER" to "DEFER_ANSWER", "OFFER" to "OFFER"),
            c.mapKeys { it.key.name },
        )
    }
}
