/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.media.AudioManager
import com.baba.callvault.services.recording.WifiCallRoute.Reason
import com.baba.callvault.services.recording.WifiCallRoute.Route
import org.junit.Assert.assertEquals
import org.junit.Test

/** Every input of the Wi-Fi-call route decision, one at a time from the case that switches. */
class WifiCallRouteTest {

    /** A Samsung Wi-Fi call, everything ready: the one case that switches. */
    private val wifiCall = WifiCallRoute.Inputs(
        mode = AudioManager.MODE_IN_COMMUNICATION,
        managedCall = true,
        voiceCallPlayers = 1,
        voipArmed = true,
        daemonConnected = true,
        alreadySwitched = false,
        appCallHeld = false,
        msSinceCaptureStart = 400,
        isSamsung = true,
    )

    private fun decide(inputs: WifiCallRoute.Inputs) = WifiCallRoute.decide(inputs)

    @Test
    fun `a Wi-Fi call with everything ready goes to the app-call mix`() {
        assertEquals(WifiCallRoute.Decision(Route.APP_CALL_MIX, Reason.WIFI_CALL), decide(wifiCall))
    }

    @Test
    fun `an ordinary modem call in IN_CALL stays on the call source`() {
        val d = decide(wifiCall.copy(mode = AudioManager.MODE_IN_CALL, voiceCallPlayers = 0))
        assertEquals(Route.CALL_SOURCE, d.route)
        assertEquals(Reason.MODE_NOT_IN_COMMUNICATION, d.reason)
    }

    @Test
    fun `IN_CALL with a voice player still stays on the call source`() {
        assertEquals(Route.CALL_SOURCE, decide(wifiCall.copy(mode = AudioManager.MODE_IN_CALL)).route)
    }

    @Test
    fun `normal and ringtone modes stay on the call source`() {
        listOf(AudioManager.MODE_NORMAL, AudioManager.MODE_RINGTONE).forEach { mode ->
            assertEquals(Route.CALL_SOURCE, decide(wifiCall.copy(mode = mode)).route)
        }
    }

    @Test
    fun `a Samsung Wi-Fi call with no voice player still switches (Fold2, #45)`() {
        // Galaxy Z Fold2 (SM-F976B, Android 17): the far side plays from a native VOIP_RX track inside
        // system_server, which is not a player, so vcPlay=0 for the whole call; voiceNet even says LTE.
        // The only marker is the mode flipping to IN_COMMUNICATION ~0.4 s into a carrier call. The
        // app-call capture records both sides there (tester, with the since-removed forced route, 2026-11-04).
        val d = decide(wifiCall.copy(voiceCallPlayers = 0, inCallSeenFirst = true))
        assertEquals(Route.APP_CALL_MIX, d.route)
        assertEquals(Reason.WIFI_CALL, d.reason)
    }

    @Test
    fun `with no voice player, an app call already up does not pass for a Wi-Fi call`() {
        // An unrecorded WhatsApp call (ignored contact, unanswered Ask me) leaves the mode in
        // IN_COMMUNICATION; answering a phone call on top of it must not switch, or the phone call loses
        // its far side. The Fold2's Wi-Fi call goes IN_CALL first and flips ~0.6 s later; this never did.
        val d = decide(wifiCall.copy(voiceCallPlayers = 0, inCallSeenFirst = false, armWanted = true)) // #695 r2: the proof path reads the policy term, here wanted
        assertEquals(Route.CALL_SOURCE, d.route)
        assertEquals(Reason.NO_IN_CALL_BEFORE, d.reason)
    }

    @Test
    fun `with a voice player the 31 Oct rule is unchanged and needs no flip`() {
        assertEquals(Route.APP_CALL_MIX, decide(wifiCall.copy(voiceCallPlayers = 1, inCallSeenFirst = false)).route)
    }

    @Test
    fun `without a voice player other makers still only log`() {
        // OnePlus/Qualcomm Wi-Fi calls run in IN_CALL and record fine on the call source; a
        // switch there loses the far side (measured on the OP9). The Samsung gate keeps them out.
        assertEquals(Reason.NOT_SAMSUNG, decide(wifiCall.copy(voiceCallPlayers = 0, inCallSeenFirst = true, isSamsung = false)).reason)
    }

    @Test
    fun `no managed call means this is not a carrier call`() {
        val d = decide(wifiCall.copy(managedCall = false))
        assertEquals(Route.CALL_SOURCE, d.route)
        assertEquals(Reason.NOT_MANAGED, d.reason)
    }

    @Test
    fun `app-call recording off stays on the call source`() {
        val d = decide(wifiCall.copy(voipArmed = false))
        assertEquals(Route.CALL_SOURCE, d.route)
        assertEquals(Reason.APP_CALLS_OFF, d.reason)
    }

    @Test
    fun `daemon down stays on the call source`() {
        val d = decide(wifiCall.copy(daemonConnected = false))
        assertEquals(Route.CALL_SOURCE, d.route)
        assertEquals(Reason.DAEMON_DOWN, d.reason)
    }

    @Test
    fun `an app call held behind this phone call keeps the call source`() {
        val d = decide(wifiCall.copy(appCallHeld = true))
        assertEquals(Route.CALL_SOURCE, d.route)
        assertEquals(Reason.APP_CALL_HELD, d.reason)
    }

    @Test
    fun `the latch never switches twice`() {
        val d = decide(wifiCall.copy(alreadySwitched = true))
        assertEquals(Route.CALL_SOURCE, d.route)
        assertEquals(Reason.ALREADY_SWITCHED, d.reason)
    }

    @Test
    fun `full truth table switches only on a ready Samsung carrier call in IN_COMMUNICATION`() {
        val bools = listOf(false, true)
        val modes = listOf(AudioManager.MODE_NORMAL, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)
        var switching = 0
        for (mode in modes) for (managed in bools) for (players in listOf(0, 2)) for (armed in bools)
            for (daemon in bools) for (switched in bools) for (held in bools) for (seen in bools) {
                val d = decide(
                    WifiCallRoute.Inputs(mode, managed, players, armed, daemon, switched, held,
                        msSinceCaptureStart = 400, isSamsung = true, inCallSeenFirst = seen)
                )
                if (d.route == Route.APP_CALL_MIX) {
                    switching++
                    assertEquals(AudioManager.MODE_IN_COMMUNICATION, mode)
                    assert(managed && armed && daemon && !switched && !held && (players > 0 || seen))
                }
            }
        // A player (31 Oct rule), with or without the flip; or no player but IN_CALL seen first (Fold2).
        assertEquals(3, switching)
    }

    @Test
    fun `no switch after the window, so a later app call on hold cannot replace the recording`() {
        val d = decide(wifiCall.copy(msSinceCaptureStart = WifiCallRoute.SWITCH_WINDOW_MS + 1))
        assertEquals(WifiCallRoute.Decision(Route.CALL_SOURCE, Reason.WINDOW_PASSED), d)
    }

    @Test
    fun `the window edge still switches and START counts as zero`() {
        assertEquals(Route.APP_CALL_MIX, decide(wifiCall.copy(msSinceCaptureStart = WifiCallRoute.SWITCH_WINDOW_MS)).route)
        assertEquals(Route.APP_CALL_MIX, decide(wifiCall.copy(msSinceCaptureStart = 0)).route)
    }

    @Test
    fun `other makers only log what would have happened`() {
        assertEquals(WifiCallRoute.Decision(Route.CALL_SOURCE, Reason.NOT_SAMSUNG), decide(wifiCall.copy(isSamsung = false)))
    }

    @Test
    fun `NOT_SAMSUNG is reported only when everything else would switch`() {
        assertEquals(Reason.MODE_NOT_IN_COMMUNICATION,
            decide(wifiCall.copy(isSamsung = false, mode = AudioManager.MODE_IN_CALL)).reason)
        assertEquals(Reason.APP_CALLS_OFF, decide(wifiCall.copy(isSamsung = false, voipArmed = false)).reason)
    }

    @Test
    fun `a change is only worth logging when the decision or what it saw changed`() {
        val a = WifiCallRoute.Observation(decide(wifiCall), "mode=IN_COMMUNICATION vcPlay=1")
        assertEquals(false, WifiCallRoute.isWorthLogging(a, a.copy()))
        assertEquals(true, WifiCallRoute.isWorthLogging(null, a))
        assertEquals(true, WifiCallRoute.isWorthLogging(a, a.copy(seen = "mode=NORMAL vcPlay=0")))
    }
    // --- #695: a Samsung Wi-Fi call that is IN_COMMUNICATION from the first read (S25 Edge): Telecom's Wi-Fi property is the proof.
    private val fromFirstRead = wifiCall.copy(voiceCallPlayers = 0, inCallSeenFirst = false, voipArmed = false, armWanted = true) // the report: app-call recording off

    @Test
    fun `695 a Samsung call IN COMMUNICATION from the first read with the Wi-Fi proof switches`() {
        assertEquals(WifiCallRoute.Decision(Route.APP_CALL_MIX, Reason.WIFI_CALL_PROVEN), WifiCallRoute.decide(fromFirstRead) { true })
    }

    @Test
    fun `695 the same call without the proof or with no proof asked stays as today`() {
        assertEquals(WifiCallRoute.Decision(Route.CALL_SOURCE, Reason.NO_IN_CALL_BEFORE), WifiCallRoute.decide(fromFirstRead) { false })
        assertEquals(WifiCallRoute.Decision(Route.CALL_SOURCE, Reason.NO_IN_CALL_BEFORE), WifiCallRoute.decide(fromFirstRead, null))
    }

    @Test
    fun `695 a Samsung VoLTE call in IN CALL never switches and the proof is never asked`() {
        var asked = 0
        val d = WifiCallRoute.decide(fromFirstRead.copy(mode = AudioManager.MODE_IN_CALL)) { asked++; true }
        assertEquals(WifiCallRoute.Decision(Route.CALL_SOURCE, Reason.MODE_NOT_IN_COMMUNICATION), d)
        assertEquals(0, asked)
    }

    @Test
    fun `695 another maker stays exactly as before and is never asked`() {
        var asked = 0
        val d = WifiCallRoute.decide(fromFirstRead.copy(isSamsung = false)) { asked++; true }
        assertEquals(WifiCallRoute.Decision(Route.CALL_SOURCE, Reason.NO_IN_CALL_BEFORE), d)
        assertEquals(0, asked)
    }

    @Test
    fun `695 the proof is asked last never when something else already stays`() {
        for (blocked in listOf(fromFirstRead.copy(armWanted = false), fromFirstRead.copy(daemonConnected = false), fromFirstRead.copy(appCallHeld = true), fromFirstRead.copy(managedCall = false))) {
            var asked = 0
            assertEquals(Route.CALL_SOURCE, WifiCallRoute.decide(blocked) { asked++; true }.route)
            assertEquals("$blocked", 0, asked)
        }
    }

    @Test
    fun `695 a call that already shows IN CALL first or a player needs no proof`() {
        var asked = 0
        assertEquals(Reason.WIFI_CALL, WifiCallRoute.decide(wifiCall.copy(voiceCallPlayers = 0, inCallSeenFirst = true)) { asked++; false }.reason)
        assertEquals(Reason.WIFI_CALL, WifiCallRoute.decide(wifiCall) { asked++; false }.reason)
        assertEquals(0, asked)
    }

    @Test
    fun `695 r2 the old Wi-Fi call reasons keep the app-call setting and only the proof path reads the policy`() {
        val oldPath = wifiCall.copy(voipArmed = false, armWanted = true)
        assertEquals(WifiCallRoute.Decision(Route.CALL_SOURCE, Reason.APP_CALLS_OFF), decide(oldPath))
        assertEquals(WifiCallRoute.Decision(Route.CALL_SOURCE, Reason.APP_CALLS_OFF), decide(oldPath.copy(voiceCallPlayers = 0, inCallSeenFirst = true)))
        assertEquals(Reason.WIFI_CALL, decide(wifiCall.copy(voipArmed = true, armWanted = false)).reason)
        var asked = 0
        assertEquals(Reason.APP_CALLS_OFF, WifiCallRoute.decide(fromFirstRead.copy(voipArmed = true, armWanted = false)) { asked++; true }.reason)
        assertEquals(0, asked)
    }

    // --- #695 r4: the proof is asked whenever 2.5.1's own path cannot switch the call.
    private val inCallFirstAppCallsOff = wifiCall.copy(voiceCallPlayers = 0, inCallSeenFirst = true, voipArmed = false, armWanted = true)
    private val playerAppCallsOff = wifiCall.copy(voiceCallPlayers = 1, inCallSeenFirst = false, voipArmed = false, armWanted = true)

    @Test
    fun `695 r4 IN CALL first or a player with app calls off switches on the proof and stays as today without it`() {
        for (call in listOf(inCallFirstAppCallsOff, playerAppCallsOff)) {
            var asked = 0
            assertEquals(WifiCallRoute.Decision(Route.APP_CALL_MIX, Reason.WIFI_CALL_PROVEN), WifiCallRoute.decide(call) { asked++; true })
            assertEquals(1, asked)
            assertEquals(WifiCallRoute.Decision(Route.CALL_SOURCE, Reason.APP_CALLS_OFF), WifiCallRoute.decide(call) { false })
            assertEquals("the start asks no proof", WifiCallRoute.Decision(Route.CALL_SOURCE, Reason.APP_CALLS_OFF), WifiCallRoute.decide(call, null))
        }
    }

    @Test
    fun `695 r4 with app calls on 2_5_1's path switches and the proof is never asked`() {
        var asked = 0
        for (call in listOf(inCallFirstAppCallsOff, playerAppCallsOff)) {
            assertEquals(WifiCallRoute.Decision(Route.APP_CALL_MIX, Reason.WIFI_CALL), WifiCallRoute.decide(call.copy(voipArmed = true)) { asked++; true })
        }
        assertEquals(0, asked)
    }

    @Test
    fun `695 r4 every call that is not ours keeps today's reason and the proof is never asked`() {
        var asked = 0
        for (call in listOf(inCallFirstAppCallsOff, playerAppCallsOff)) {
            val cases = listOf(
                call.copy(armWanted = false) to Reason.APP_CALLS_OFF,
                call.copy(isSamsung = false) to Reason.APP_CALLS_OFF,
                call.copy(isSamsung = false, voipArmed = true) to Reason.NOT_SAMSUNG,
                call.copy(mode = AudioManager.MODE_IN_CALL) to Reason.MODE_NOT_IN_COMMUNICATION,
                call.copy(msSinceCaptureStart = WifiCallRoute.SWITCH_WINDOW_MS + 1) to Reason.WINDOW_PASSED,
                call.copy(appCallHeld = true) to Reason.APP_CALL_HELD,
                call.copy(daemonConnected = false) to Reason.APP_CALLS_OFF,
                call.copy(daemonConnected = false, voipArmed = true) to Reason.DAEMON_DOWN,
            )
            for ((inputs, reason) in cases) assertEquals("$inputs", WifiCallRoute.Decision(Route.CALL_SOURCE, reason), WifiCallRoute.decide(inputs) { asked++; true })
        }
        assertEquals(0, asked)
    }
}
