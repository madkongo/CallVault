/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import android.media.AudioManager
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.callswitch.ShippedRouteGate
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild

/**
 * G02-D3 r5 H4 (coordinator decision 2026-12-04): until K3 exists, a Samsung call whose VOICE_CALL has NO side at all (the #45 Fold2 case) runs 2.5.1's shipped route, with the new route's
 * switch ON. The real service decides; only the runs and the launch of the switch are seams.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShippedRouteStepTest {
    @Before fun setUp() {
        com.baba.callvault.services.recording.callswitch.CallSwitchEnable.overrideForTest(true)
        mockkObject(VoipTelephonyGate); every { VoipTelephonyGate.managedCallInProgress(any()) } returns true
        mockkObject(RecorderConnection); every { RecorderConnection.isConnected } returns true
    }

    @After fun tearDown() { unmockkAll() }

    private fun fold2Call(manufacturer: String = "samsung", voipSetting: Boolean = true, msIntoCall: Long = 800L): RecordingForegroundService {
        ShadowBuild.setManufacturer(manufacturer)
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        AppPreferences(service).setVoipRecordingEnabled(voipSetting)
        val audio = service.getSystemService(AudioManager::class.java)
        audio.mode = AudioManager.MODE_IN_CALL
        service.routeDecisionForTest() // the route sees IN_CALL first, as a Wi-Fi call's mode does
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        service.setCaptureStartedAtForTest(android.os.SystemClock.elapsedRealtime() - msIntoCall)
        return service
    }

    private fun active() = RecordingServiceState.Active(mockk<AudioRecordingEngine>(relaxed = true).also { every { it.isLocalFallback } returns false }, false, mockk(relaxed = true))

    private val noSideAtAll = longArrayOf(-1, -1, 1_600, 1_600, 1_600, -1)
    private val nearSoundFarZero = longArrayOf(-1, -1, 0, 4_000, 4_000, -1)

    @Test fun `a Samsung call with the app-call setting on whose VOICE_CALL has no side at all starts 2_5_1's shipped switch`() {
        val service = fold2Call()
        val launched = ArrayList<WifiCallRoute.Reason>()
        assertTrue(service.shippedRouteStep(active(), readRuns = { noSideAtAll }, launch = { r, _ -> launched += r }))
        assertEquals(listOf(WifiCallRoute.Reason.WIFI_CALL), launched)
    }

    @Test fun `a call with a near side on VOICE_CALL is left to the new route, no microphone path is started`() {
        val service = fold2Call()
        val launched = ArrayList<WifiCallRoute.Reason>()
        assertFalse(service.shippedRouteStep(active(), readRuns = { nearSoundFarZero }, launch = { r, _ -> launched += r }))
        assertTrue(launched.isEmpty())
    }

    @Test fun `a call that the shipped route never switched stays off it, a non-Samsung phone, the setting off, and a call past the 5 s window`() {
        for (build in listOf({ fold2Call(manufacturer = "google") }, { fold2Call(voipSetting = false) }, { fold2Call(msIntoCall = 6_000L) })) {
            val case = build() // built one at a time: the maker is a process-wide shadow
            val launched = ArrayList<WifiCallRoute.Reason>()
            assertFalse(case.shippedRouteStep(active(), readRuns = { noSideAtAll }, launch = { r, _ -> launched += r }))
            assertTrue(launched.isEmpty())
        }
    }

    private fun read(near: com.baba.callvault.services.recording.callswitch.NearKnowledge, mix: com.baba.callvault.services.recording.callswitch.MixAnswer = com.baba.callvault.services.recording.callswitch.MixAnswer.READY) =
        com.baba.callvault.services.recording.callswitch.RouteInputs(
            nowMs = 0, managedCall = com.baba.callvault.services.recording.callswitch.CallRead.UP, mode = com.baba.callvault.services.recording.callswitch.ModeKind.IN_COMMUNICATION, modeEpoch = 1,
            inCallSeenFirst = true, voiceCommPlayerExists = true, appCallHeld = false, mix = mix, engineCanSwitch = true, near = near, vcFarRunMs = 0, sinkFarRunMs = 0, vcFarHasRecentSound = true,
            probe = com.baba.callvault.services.recording.callswitch.ProbeState.NOT_RUN,
        )

    @Test fun `an S24-like call with a voice player and no learned map gets 2_5_1's switch with the new route's switch ON, and the same decision with it OFF`() {
        val nearUnknown = read(com.baba.callvault.services.recording.callswitch.NearKnowledge.UNKNOWN)
        val on = fold2Call()
        com.baba.callvault.services.recording.callswitch.CallSwitchEnable.overrideForTest(true)
        val onDecision = on.routeDecisionForTest()
        val whys = ArrayList<com.baba.callvault.services.recording.callswitch.RouteReason>()
        assertTrue(on.shippedRouteStep(active(), readRuns = { nearSoundFarZero }, launch = { _, w -> whys += w }, lastRead = { nearUnknown }))
        assertEquals(listOf(com.baba.callvault.services.recording.callswitch.RouteReason.SHIPPED_NO_MAP), whys)
        com.baba.callvault.services.recording.callswitch.CallSwitchEnable.overrideForTest(false)
        val offDecision = fold2Call().routeDecisionForTest()
        assertEquals("OFF decides what ON decides: 2.5.1's route", onDecision, offDecision)
        assertEquals(WifiCallRoute.Route.APP_CALL_MIX, offDecision.route)
    }

    @Test fun `every other reason the new route cannot act hands the call to 2_5_1, and a route that can act keeps it`() {
        val k = com.baba.callvault.services.recording.callswitch.NearKnowledge.MAP_LEARNED
        val m = com.baba.callvault.services.recording.callswitch.MixAnswer.entries.associateBy { it.name }
        val cases = listOf(
            read(com.baba.callvault.services.recording.callswitch.NearKnowledge.RUNS_UNSUPPORTED) to true,
            read(k, m.getValue("RECORDER_OLD")) to true, read(k, m.getValue("UNAVAILABLE")) to true, read(k, m.getValue("UNKNOWN")) to true,
            read(k) to false, read(k, m.getValue("USER_OFF")) to false, read(k, m.getValue("NOT_ARMED")) to false,
        )
        for ((inputs, handed) in cases) {
            val launched = ArrayList<WifiCallRoute.Reason>()
            assertEquals("${inputs.near}/${inputs.mix}", handed, fold2Call().shippedRouteStep(active(), readRuns = { nearSoundFarZero }, launch = { r, _ -> launched += r }, lastRead = { inputs }))
        }
    }

    @Test fun `the user's opt-out is respected in every case, no map, no runs, no side at all, and nothing is launched`() {
        val u = com.baba.callvault.services.recording.callswitch.MixAnswer.USER_OFF
        val kn = com.baba.callvault.services.recording.callswitch.NearKnowledge.entries
        for (near in kn) {
            val launched = ArrayList<WifiCallRoute.Reason>()
            assertFalse("$near", fold2Call().shippedRouteStep(active(), readRuns = { noSideAtAll }, launch = { r, _ -> launched += r }, lastRead = { read(near, u) }))
            assertTrue(launched.isEmpty())
        }
        assertEquals(null, ShippedRouteGate.standDownReason(read(com.baba.callvault.services.recording.callswitch.NearKnowledge.UNKNOWN, u), noSideAtAll))
    }

    @Test fun `with no route read yet, the opt-out setting itself keeps the shipped switch from starting`() {
        val optedOut = fold2Call()
        AppPreferences(optedOut).setWifiBothSidesEnabled(false)
        val launched = ArrayList<WifiCallRoute.Reason>()
        assertFalse(optedOut.shippedRouteStep(active(), readRuns = { noSideAtAll }, launch = { r, _ -> launched += r }, lastRead = { null }))
        assertTrue(launched.isEmpty())
        val optedIn = fold2Call()
        AppPreferences(optedIn).setWifiBothSidesEnabled(true)
        assertTrue("setting on, no read: 2.5.1's route still runs", optedIn.shippedRouteStep(active(), readRuns = { noSideAtAll }, launch = { r, _ -> launched += r }, lastRead = { null }))
    }

    @Test fun `the gate wants both of VOICE_CALL's channels at zero for 1_5 s, from a recorder that publishes the runs`() {
        assertTrue(ShippedRouteGate.noSideProven(noSideAtAll))
        assertFalse(ShippedRouteGate.noSideProven(longArrayOf(-1, -1, 1_499, 5_000, 5_000, -1)))
        assertFalse(ShippedRouteGate.noSideProven(longArrayOf(-1, -1, 1_600, 1_400, 1_400, -1)))
        assertFalse("runs unknown (-1) are no proof", ShippedRouteGate.noSideProven(longArrayOf(-1, -1, -1, -1, -1, -1)))
        assertFalse("an old recorder's two values are no proof", ShippedRouteGate.noSideProven(longArrayOf(5_000, 5_000)))
    }
    // --- #695: the S25 Edge's Wi-Fi call, IN_COMMUNICATION from the first read, app-call recording off, handoff with the takeover off.
    private fun s25EdgeCall(manufacturer: String = "samsung", msIntoCall: Long = 1_200L): RecordingForegroundService {
        ShadowBuild.setManufacturer(manufacturer)
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        AppPreferences(service).setVoipRecordingEnabled(false)
        service.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_IN_COMMUNICATION
        service.setCaptureStartedAtForTest(android.os.SystemClock.elapsedRealtime() - msIntoCall)
        return service
    }

    private val handoffTakeoverOff = read(com.baba.callvault.services.recording.callswitch.NearKnowledge.UNKNOWN, com.baba.callvault.services.recording.callswitch.MixAnswer.UNAVAILABLE)
        .copy(inCallSeenFirst = false, voiceCommPlayerExists = false)

    @Test fun `695 the reports call with Telecom saying Wi-Fi starts the shipped switch even with app-call recording off`() {
        val launched = ArrayList<WifiCallRoute.Reason>()
        assertTrue(s25EdgeCall().shippedRouteStep(active(), readRuns = { nearSoundFarZero }, launch = { r, _ -> launched += r }, lastRead = { handoffTakeoverOff }, wifiProven = { true }, mixCheck = { com.baba.callvault.server.SwitchCode.READY }))
        assertEquals(listOf(WifiCallRoute.Reason.WIFI_CALL_PROVEN), launched)
    }

    @Test fun `695 the same call with no Wi-Fi proof stays and another maker is never asked`() {
        val launched = ArrayList<WifiCallRoute.Reason>()
        assertFalse(s25EdgeCall().shippedRouteStep(active(), readRuns = { nearSoundFarZero }, launch = { r, _ -> launched += r }, lastRead = { handoffTakeoverOff }, wifiProven = { false }))
        var asked = 0
        assertFalse(s25EdgeCall(manufacturer = "OnePlus").shippedRouteStep(active(), readRuns = { nearSoundFarZero }, launch = { r, _ -> launched += r }, lastRead = { handoffTakeoverOff }, wifiProven = { asked++; true }))
        assertTrue(launched.isEmpty())
        assertEquals(0, asked)
    }

    @Test fun `695 a proof-switched call stays with the shipped route even where the new route could act and the opt-out still wins`() {
        val canAct = read(com.baba.callvault.services.recording.callswitch.NearKnowledge.MAP_LEARNED).copy(inCallSeenFirst = false, voiceCommPlayerExists = false)
        val whys = ArrayList<com.baba.callvault.services.recording.callswitch.RouteReason>()
        assertTrue(s25EdgeCall().shippedRouteStep(active(), readRuns = { nearSoundFarZero }, launch = { _, w -> whys += w }, lastRead = { canAct }, wifiProven = { true }, mixCheck = { com.baba.callvault.server.SwitchCode.READY }))
        assertEquals(listOf(com.baba.callvault.services.recording.callswitch.RouteReason.SHIPPED_NEW_ROUTE_REFUSED), whys)
        val optedOut = canAct.copy(mix = com.baba.callvault.services.recording.callswitch.MixAnswer.USER_OFF)
        assertFalse(s25EdgeCall().shippedRouteStep(active(), readRuns = { nearSoundFarZero }, launch = { _, w -> whys += w }, lastRead = { optedOut }, wifiProven = { true }, mixCheck = { com.baba.callvault.server.SwitchCode.READY }))
        val bothSidesOff = s25EdgeCall().also { AppPreferences(it).setWifiBothSidesEnabled(false) }
        assertFalse("app calls off and Wi-Fi both sides off: the mix is not armed", bothSidesOff.shippedRouteStep(active(), readRuns = { nearSoundFarZero }, launch = { _, w -> whys += w }, lastRead = { canAct }, wifiProven = { true }, mixCheck = { com.baba.callvault.server.SwitchCode.READY }))
        assertEquals(1, whys.size)
    }

    @Test fun `695 r2 a proven call never switches onto a mix the recorder did not answer READY`() {
        val launched = ArrayList<WifiCallRoute.Reason>()
        for (check in listOf(com.baba.callvault.server.SwitchCode.MIX_NOT_ARMED, com.baba.callvault.server.SwitchCode.MIX_TOO_LATE, com.baba.callvault.server.SwitchCode.REFUSED_OTHER_CAPTURE, com.baba.callvault.server.SwitchCode.MIX_UNAVAILABLE, null)) {
            assertFalse("$check", s25EdgeCall().shippedRouteStep(active(), readRuns = { nearSoundFarZero }, launch = { r, _ -> launched += r }, lastRead = { handoffTakeoverOff }, wifiProven = { true }, mixCheck = { check }))
        }
        assertTrue(launched.isEmpty())
    }

    @Test fun `695 r2 the old Wi-Fi call path keeps the app-call setting even with both sides on`() {
        val service = fold2Call(voipSetting = false).also { AppPreferences(it).setWifiBothSidesEnabled(true) }
        val launched = ArrayList<WifiCallRoute.Reason>()
        assertFalse(service.shippedRouteStep(active(), readRuns = { noSideAtAll }, launch = { r, _ -> launched += r }, mixCheck = { com.baba.callvault.server.SwitchCode.READY }))
        assertTrue(launched.isEmpty())
    }

    // --- #695 r4: the proof also where IN_CALL came first with app calls off, over the whole window; the real proof reads a stand-in recorder.
    private val ready = { com.baba.callvault.server.SwitchCode.READY }

    /** The recorder answers every Telecom read with [transport], [afterMs] later on the phone's clock. Returns the reads made. */
    private fun recorderSays(transport: String, afterMs: Long = 0): () -> Int {
        var reads = 0
        val recorder = mockk<com.baba.callvault.server.IRecorderService>(relaxed = true)
        every { recorder.diagnosticDump(any(), any()) } answers {
            reads++
            if (afterMs > 0) org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(afterMs))
            transport
        }
        every { RecorderConnection.service } returns recorder
        return { reads }
    }
    private val saysWifi = "v1;transport=WIFI;why=PROP_WIFI"
    private val saysMobile = "v1;transport=MOBILE;why=NO_PROP_WIFI"

    @Test fun `695 r4 a call that showed IN CALL first with app calls off starts the shipped switch on Telecom's word`() {
        recorderSays(saysWifi)
        val launched = ArrayList<Pair<WifiCallRoute.Reason, com.baba.callvault.services.recording.callswitch.RouteReason>>()
        val lastRead = handoffTakeoverOff.copy(inCallSeenFirst = true)
        assertTrue(fold2Call(voipSetting = false).shippedRouteStep(active(), readRuns = { nearSoundFarZero }, launch = { r, w -> launched += r to w }, lastRead = { lastRead }, mixCheck = ready))
        assertEquals(listOf(WifiCallRoute.Reason.WIFI_CALL_PROVEN to com.baba.callvault.services.recording.callswitch.RouteReason.SHIPPED_NO_MAP), launched)
        recorderSays(saysMobile)
        assertFalse(fold2Call(voipSetting = false).shippedRouteStep(active(), readRuns = { nearSoundFarZero }, launch = { r, w -> launched += r to w }, lastRead = { lastRead }, mixCheck = ready))
        assertEquals(1, launched.size)
    }

    @Test fun `695 r4 a Telecom read begun at 4_9 s and answered past the window starts no switch`() {
        val launched = ArrayList<WifiCallRoute.Reason>()
        val late = recorderSays(saysWifi, afterMs = 200)
        assertFalse(s25EdgeCall(msIntoCall = 4_900).shippedRouteStep(active(), readRuns = { nearSoundFarZero }, launch = { r, _ -> launched += r }, lastRead = { handoffTakeoverOff }, mixCheck = ready))
        assertEquals(1, late())
        assertTrue(launched.isEmpty())
        recorderSays(saysWifi, afterMs = 50)
        assertTrue("answered in time", s25EdgeCall(msIntoCall = 4_900).shippedRouteStep(active(), readRuns = { nearSoundFarZero }, launch = { r, _ -> launched += r }, lastRead = { handoffTakeoverOff }, mixCheck = ready))
        assertEquals(1, launched.size)
    }

    @Test fun `695 r4 twenty seconds in an unproven call is read once for the log and never switches`() {
        val launched = ArrayList<WifiCallRoute.Reason>()
        val call = s25EdgeCall(msIntoCall = 3_000)
        fun step() = call.shippedRouteStep(active(), launch = { r, _ -> launched += r }, lastRead = { handoffTakeoverOff }, mixCheck = ready)
        val early = recorderSays(saysMobile)
        assertFalse(step())
        assertEquals(1, early())
        val late = recorderSays(saysWifi)
        call.setCaptureStartedAtForTest(android.os.SystemClock.elapsedRealtime() - 20_500)
        repeat(3) { assertFalse(step()) }
        assertEquals("one read, whatever it says", 1, late())
        assertTrue(launched.isEmpty())
    }

    @Test fun `695 r4 no late read once the call ended nor without a carrier call nor on another maker nor in IN CALL`() {
        /** The Telecom reads one call makes at its 20 s tick, after [change]; one call at a time, the maker and the audio mode are the phone's. */
        fun lateReads(manufacturer: String = "samsung", change: (RecordingForegroundService) -> Unit = {}): Int {
            every { VoipTelephonyGate.managedCallInProgress(any()) } returns true
            recorderSays(saysMobile)
            val call = s25EdgeCall(manufacturer, msIntoCall = 3_000)
            fun step() = call.shippedRouteStep(active(), lastRead = { handoffTakeoverOff }, mixCheck = ready)
            step() // its early transport line
            call.setCaptureStartedAtForTest(android.os.SystemClock.elapsedRealtime() - 20_500)
            change(call)
            val reads = recorderSays(saysMobile)
            step()
            return reads()
        }
        assertEquals("a live Samsung carrier call is read", 1, lateReads())
        assertEquals("ended", 0, lateReads { RecordingForegroundService::class.java.getDeclaredField("stopRequested").apply { isAccessible = true }.set(it, true) })
        assertEquals("no carrier call", 0, lateReads { every { VoipTelephonyGate.managedCallInProgress(any()) } returns false })
        assertEquals("IN_CALL", 0, lateReads { it.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_IN_CALL })
        assertEquals("another maker", 0, lateReads("OnePlus"))
    }

    @Test fun `695 r4 the new route keeps a proven call it can act on or already switched`() {
        val mapped = read(com.baba.callvault.services.recording.callswitch.NearKnowledge.MAP_LEARNED)
        val sink = com.baba.callvault.services.recording.callswitch.FarChoice.SINK
        val launched = ArrayList<WifiCallRoute.Reason>()
        val kept = listOf(mapped, mapped.copy(voiceCommPlayerExists = false), mapped.copy(inCallSeenFirst = false), handoffTakeoverOff.copy(recorderFar = sink), mapped.copy(inCallSeenFirst = false, voiceCommPlayerExists = false, recorderFar = sink))
        for (inputs in kept) for (runs in listOf(nearSoundFarZero, noSideAtAll).take(if (inputs.recorderFar == sink) 2 else 1)) {
            assertFalse("$inputs", s25EdgeCall().shippedRouteStep(active(), readRuns = { runs }, launch = { r, _ -> launched += r }, lastRead = { inputs }, wifiProven = { true }, mixCheck = ready))
        }
        assertTrue(launched.isEmpty())
    }

    @Test fun `695 r4 with no route read yet a proven call switches as before and the opt-out setting still keeps it off`() {
        val launched = ArrayList<WifiCallRoute.Reason>()
        fun step(service: RecordingForegroundService) = service.shippedRouteStep(active(), readRuns = { nearSoundFarZero }, launch = { r, _ -> launched += r }, lastRead = { null }, wifiProven = { true }, mixCheck = ready)
        assertTrue(step(s25EdgeCall()))
        val optedOut = s25EdgeCall().also { AppPreferences(it).setVoipRecordingEnabled(true); AppPreferences(it).setWifiBothSidesEnabled(false) } // app calls on: the policy is wanted, only the opt-out stops it
        assertFalse(step(optedOut))
        assertEquals(1, launched.size)
    }

    // --- BabApps #701
    private fun stop(service: RecordingForegroundService) = RecordingForegroundService::class.java.getDeclaredField("stopRequested").apply { isAccessible = true }.set(service, true)

    @Test fun `701 a call that ends during the route's last reads starts no switch`() {
        val launched = ArrayList<WifiCallRoute.Reason>()
        val old = fold2Call()
        assertFalse(old.shippedRouteStep(active(), readRuns = { stop(old); noSideAtAll }, launch = { r, _ -> launched += r }))
        val proven = s25EdgeCall()
        assertFalse(proven.shippedRouteStep(active(), readRuns = { nearSoundFarZero }, launch = { r, _ -> launched += r }, lastRead = { handoffTakeoverOff }, wifiProven = { true }, mixCheck = { stop(proven); com.baba.callvault.server.SwitchCode.READY }))
        assertTrue("$launched", launched.isEmpty())
    }

    @Test fun `701 with both sides off Telecom is not asked for the Wi-Fi proof, and with it on it is`() {
        var asked = 0
        fun step(bothSides: Boolean) = s25EdgeCall().also { AppPreferences(it).setVoipRecordingEnabled(true); AppPreferences(it).setWifiBothSidesEnabled(bothSides) } // app calls on: the policy is wanted either way
            .shippedRouteStep(active(), readRuns = { nearSoundFarZero }, launch = { _, _ -> }, lastRead = { handoffTakeoverOff }, wifiProven = { asked++; true }, mixCheck = ready)
        assertFalse(step(bothSides = false))
        assertEquals(0, asked)
        assertTrue(step(bothSides = true))
        assertTrue("$asked", asked > 0)
    }

    @Test fun `701 a proven call left to the new route says so once, with what that route had read`() {
        val mapped = read(com.baba.callvault.services.recording.callswitch.NearKnowledge.MAP_LEARNED).copy(inCallSeenFirst = false)
        val call = s25EdgeCall()
        repeat(3) { assertFalse(call.shippedRouteStep(active(), readRuns = { nearSoundFarZero }, launch = { _, _ -> }, lastRead = { mapped }, wifiProven = { true }, mixCheck = ready)) }
        val said = com.baba.callvault.system.diagnostics.CallDecisionJournal.readForReport(call).orEmpty().lines().filter { "left to the new route" in it }
        assertEquals("$said", 1, said.size)
        assertTrue(said.single(), "(mix=READY near=MAP_LEARNED far=" in said.single())
    }
}
