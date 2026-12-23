/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import com.baba.callvault.server.SwitchCode
import com.baba.callvault.server.WifiTransport
import com.baba.callvault.server.WifiWhy
import com.baba.callvault.utils.safelog.SafeLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #695: one call's Wi-Fi proof, its bounds and its always-on lines. */
class WifiCallProofTest {
    private var now = 10_000L
    private val lines = ArrayList<String>()
    private var answers = ArrayDeque<String?>()
    private var reads = 0

    private fun proof() = WifiCallProof(read = { reads++; answers.removeFirstOrNull() }, clock = { now }, log = { l: SafeLine -> lines += l.render() })

    @Test fun `a Wi-Fi answer proves the call and is kept with one line`() {
        answers = ArrayDeque(listOf("v1;transport=WIFI;why=PROP_WIFI"))
        val p = proof()
        assertTrue(p.proven())
        now += 5_000
        assertTrue(p.proven())
        assertEquals(1, reads)
        assertEquals(listOf("wifi call transport: WIFI why=PROP_WIFI read=1 at=0ms"), lines)
    }

    @Test fun `an older recorder a garbled answer and the apps own failures are unknown with their reason never proof`() {
        val cases = listOf(
            null to WifiWhy.RECORDER_NO_ANSWER, "garbage" to WifiWhy.BAD_ANSWER, "v1;transport=WIFI;why=NEW_WORD" to WifiWhy.BAD_ANSWER,
            "v1;transport=UNKNOWN;why=RECORDER_DOWN" to WifiWhy.RECORDER_DOWN, "v1;transport=UNKNOWN;why=TIMED_OUT" to WifiWhy.TIMED_OUT,
            "v1;transport=MOBILE;why=NO_PROP_WIFI" to WifiWhy.NO_PROP_WIFI,
        )
        for ((answer, why) in cases) {
            answers = ArrayDeque(listOf(answer)); lines.clear()
            val p = proof()
            assertFalse("$answer", p.proven())
            assertEquals("$answer", why, p.last.why)
            assertTrue("$answer: ${lines.single()}", lines.single().contains("why=${why.name}"))
        }
        assertEquals(WifiTransport.MOBILE, WifiCallProof.parse("v1;transport=MOBILE;why=NO_PROP_WIFI").transport)
    }

    @Test fun `a call that never proves is read at most six times at least a second apart`() {
        answers = ArrayDeque(List(10) { "v1;transport=UNKNOWN;why=TELECOM_UNREAD" })
        val p = proof()
        repeat(40) { p.proven(); now += 300 }
        assertEquals(6, reads)
        assertEquals(6, lines.size)
        val p2 = proof(); reads = 0
        p2.proven(); p2.proven(); now += 999; p2.proven()
        assertEquals("no second read inside the gap", 1, reads)
    }

    @Test fun `a call that never needs the proof still gets one transport line two seconds in`() {
        answers = ArrayDeque(listOf("v1;transport=MOBILE;why=NO_PROP_WIFI", "v1;transport=MOBILE;why=NO_PROP_WIFI"))
        val p = proof()
        p.logOnce(1_999, { true }, { true })
        assertEquals(0, reads)
        p.logOnce(2_000, { true }, { true })
        now += 2_000
        p.logOnce(4_000, { true }, { true })
        assertEquals(1, reads)
        assertEquals(listOf("wifi call transport: MOBILE why=NO_PROP_WIFI read=1 at=0ms"), lines)
    }

    @Test fun `the shipped decision is said on each change at most eight times`() {
        val p = proof()
        val stay = WifiCallRoute.Decision(WifiCallRoute.Route.CALL_SOURCE, WifiCallRoute.Reason.NO_IN_CALL_BEFORE)
        val go = WifiCallRoute.Decision(WifiCallRoute.Route.APP_CALL_MIX, WifiCallRoute.Reason.WIFI_CALL_PROVEN)
        val seen = WifiCallRoute.Inputs(
            mode = android.media.AudioManager.MODE_IN_COMMUNICATION, managedCall = true, voiceCallPlayers = 2, voipArmed = false, daemonConnected = true,
            alreadySwitched = false, appCallHeld = false, msSinceCaptureStart = 0, isSamsung = true, inCallSeenFirst = true, bothSidesSetting = true,
        )
        p.noteDecision(stay, seen); p.noteDecision(stay, seen.copy(voiceCallPlayers = 0)); p.noteDecision(go, seen.copy(inCallSeenFirst = false, voipArmed = true, bothSidesSetting = false, voiceCallPlayers = 0))
        assertEquals(
            listOf(
                "wifi route: CALL_SOURCE reason=NO_IN_CALL_BEFORE mode=IN_COMMUNICATION incallfirst=true players=2 appcalls=false bothsides=true",
                "wifi route: APP_CALL_MIX reason=WIFI_CALL_PROVEN mode=IN_COMMUNICATION incallfirst=false players=0 appcalls=true bothsides=false",
            ), lines,
        )
        p.noteStart(stay, seen.copy(audioRead = false))
        assertEquals("audio state that could not be read is never said as a mode", "wifi route at start: CALL_SOURCE reason=NO_IN_CALL_BEFORE mode=UNKNOWN incallfirst=true players=2 appcalls=false bothsides=true", lines.removeAt(2))
        repeat(20) { p.noteDecision(if (it % 2 == 0) stay else go, seen) }
        assertEquals(WifiCallProof.MAX_DECISION_LINES, lines.size)
    }

    @Test fun `the report says the setting or exactly why it is unknown`() {
        assertEquals("setting=off pref=CELLULAR_PREFERRED registered=no", WifiCallProof.settingForReport { "setting=off pref=CELLULAR_PREFERRED registered=no" })
        assertEquals("unknown (recorder not connected)", WifiCallProof.settingForReport { "v1;transport=UNKNOWN;why=RECORDER_DOWN" })
        assertTrue(WifiCallProof.settingForReport { null }.startsWith("unknown (the recorder did not answer"))
        assertTrue(WifiCallProof.settingForReport { throw IllegalStateException() }.startsWith("unknown ("))
    }

    @Test fun `r2 another maker or a call not in communication is not read and says why once`() {
        val p = proof()
        var modeAsked = 0
        p.logOnce(2_000, { false }, { modeAsked++; true })
        p.logOnce(3_000, { false }, { modeAsked++; true })
        val volte = proof()
        volte.logOnce(2_000, { true }, { false })
        assertEquals(0, reads)
        assertEquals(0, modeAsked)
        assertEquals(listOf("wifi call transport: not read (why=NOT_SAMSUNG)", "wifi call transport: not read (why=NOT_IN_COMMUNICATION)"), lines)
    }

    @Test fun `r2 a busy read is not one of the six and is tried again after the gap`() {
        answers = ArrayDeque(listOf("v1;transport=UNKNOWN;why=BUSY", "v1;transport=UNKNOWN;why=TELECOM_BUSY") + List(6) { "v1;transport=UNKNOWN;why=TELECOM_TIMEOUT" })
        val p = proof()
        repeat(10) { p.proven(); now += 1_000 }
        assertEquals(8, reads)
        assertEquals(WifiCallProof.MAX_READS, p.reads)
        assertEquals(WifiWhy.TELECOM_TIMEOUT, p.last.why)
    }

    @Test fun `r2 a recorder that answers busy all call long gets one transport line, not one a second`() {
        answers = ArrayDeque(List(30) { "v1;transport=UNKNOWN;why=BUSY" })
        val p = proof()
        var at = 2_000L
        repeat(20) { p.logOnce(at, { true }, { true }); at += 1_000; now += 1_000 }
        assertEquals(1, lines.count { it.startsWith("wifi call transport:") })
    }

    @Test fun `r2 a mobile answer logs the property words it carried`() {
        answers = ArrayDeque(listOf("v1;transport=MOBILE;why=NO_PROP_WIFI;props=HD,CROSS_SIM,BOGUS"))
        proof().proven()
        assertEquals(listOf("wifi call transport: MOBILE why=NO_PROP_WIFI read=1 at=0ms", "wifi call props: HD,CROSS_SIM,NEW_WORD"), lines)
    }

    @Test fun `r2 a proof-switched call refuses any mix check but READY and says each answer once`() {
        val p = proof()
        assertFalse(p.mixReady(SwitchCode.MIX_TOO_LATE))
        assertFalse(p.mixReady(SwitchCode.MIX_TOO_LATE))
        assertFalse(p.mixReady(SwitchCode.MIX_NOT_ARMED))
        assertFalse(p.mixReady(null))
        assertTrue(p.mixReady(SwitchCode.READY))
        assertEquals(listOf("wifi route: not switched, mix check=MIX_TOO_LATE", "wifi route: not switched, mix check=MIX_NOT_ARMED", "wifi route: not switched, mix check=UNKNOWN"), lines)
    }

    // --- r4: reads over the whole window, `at=`, and the one late log read.
    private fun timedProof(readTakesMs: Long = 0) = (now).let { start ->
        WifiCallProof(read = { reads++; now += readTakesMs; answers.removeFirstOrNull() }, clock = { now }, log = { lines += it.render() }, sinceStart = { now - start })
    }
    private val mobile = "v1;transport=MOBILE;why=NO_PROP_WIFI"
    private val wifi = "v1;transport=WIFI;why=PROP_WIFI"

    @Test fun `r4 a Wi-Fi property first seen on a read between three and five seconds proves the call and the lines say when`() {
        answers = ArrayDeque(List(4) { mobile } + wifi)
        val p = timedProof()
        repeat(4) { assertFalse(p.proven()); now += 1_000 }
        assertTrue(p.proven())
        assertEquals(5, reads)
        assertEquals("wifi call transport: MOBILE why=NO_PROP_WIFI read=4 at=3000ms", lines[3])
        assertEquals("wifi call transport: WIFI why=PROP_WIFI read=5 at=4000ms", lines[4])
    }

    @Test fun `r4 a read begun inside the window and answered after it proves nothing`() {
        answers = ArrayDeque(listOf(wifi))
        val p = timedProof(readTakesMs = 200)
        now += 4_900
        assertFalse(p.proven())
        assertEquals(listOf("wifi call transport: WIFI why=PROP_WIFI read=1 at=5100ms"), lines)
    }

    @Test fun `r4 a read answered at the window's last moment still proves the call`() {
        answers = ArrayDeque(listOf(wifi))
        val p = timedProof(readTakesMs = 100)
        now += 4_900
        assertTrue(p.proven())
    }

    @Test fun `r4 an unproven call gets one log read twenty seconds in and its Wi-Fi answer is never a proof`() {
        answers = ArrayDeque(listOf(mobile, wifi, mobile, wifi))
        val p = timedProof()
        assertFalse(p.proven())
        now += 19_999
        p.logLate(19_999, { true }, { true }, { true })
        assertEquals("not before twenty seconds", 1, reads)
        now += 1
        repeat(3) { p.logLate(20_000L + it, { true }, { true }, { true }) }
        assertEquals("once", 2, reads)
        assertEquals("wifi call transport: WIFI why=PROP_WIFI read=2 at=20000ms", lines.last())
        assertEquals("the late answer is not kept", WifiTransport.MOBILE, p.last.transport)
        assertEquals("nor counted", 1, p.reads)
    }

    @Test fun `r4 the late log read is not made after a proof nor on another maker nor outside communication nor without a carrier call`() {
        answers = ArrayDeque(List(9) { wifi })
        val proven = timedProof()
        assertTrue(proven.proven())
        proven.logLate(20_000, { true }, { true }, { true })
        assertEquals(1, reads)
        var asked = 0
        timedProof().logLate(20_000, { false }, { asked++; true }, { asked++; true })
        assertEquals("another maker is asked nothing more", 0, asked)
        timedProof().logLate(20_000, { true }, { false }, { true })
        val appCall = timedProof()
        appCall.logLate(20_000, { true }, { true }, { false })
        appCall.logLate(21_000, { true }, { true }, { true })
        assertEquals("tried once, also when it was refused", 1, reads)
    }
}
