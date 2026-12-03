/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** G02-D3 (#393, R1-M1 / F1): the single exempt class, 2.5.1's gate term for term, and the K3 microphone run. */
class R1CarveOutTest {
    private val all = ShippedInputs(true, 800, true, true, true, false, true, true, true)
    private val samsung = ShippedMicClearance { true }
    private val other = ShippedMicClearance { false }

    @Test fun `all eight terms true and no side proven within 5 s clears the shipped row`() {
        val r = samsung.evaluate(all)
        assertTrue(r.cleared); assertEquals(9, r.terms.size)
    }

    @Test fun `the app call setting off, with the policy armed by D3-1, gives no microphone`() {
        assertFalse(samsung.evaluate(all.copy(appCallSettingOn = false)).cleared)
    }

    @Test fun `5 point 1 seconds after the capture started gives no microphone, 5 s still does`() {
        assertFalse(samsung.evaluate(all.copy(msSinceCaptureStart = 5_100)).cleared)
        assertTrue(samsung.evaluate(all.copy(msSinceCaptureStart = 5_000)).cleared)
    }

    @Test fun `a maker that is not Samsung gives no microphone`() {
        assertFalse(other.evaluate(all).cleared)
        assertEquals(false, other.evaluate(all).terms.first { it.first == "samsung" }.second)
    }

    @Test fun `an S24 like phone, a listed player and the near side on the voice call, has no side-lost proof so no microphone`() {
        assertFalse(samsung.evaluate(all.copy(voiceCallHasNoSideFor1500ms = false)).cleared)
    }

    @Test fun `every other term of the shipped gate blocks it alone`() {
        for (blocked in listOf(all.copy(managedCall = false), all.copy(modeInCommunication = false), all.copy(voiceCommPlayerExists = false, inCallSeenFirst = false),
            all.copy(appCallHeld = true), all.copy(daemonConnected = false))) assertFalse(samsung.evaluate(blocked).cleared)
        assertTrue("a player alone stands in for IN_CALL first", samsung.evaluate(all.copy(inCallSeenFirst = false)).cleared)
    }

    @Test fun `there is no debug force input to the shipped gate`() {
        val names = ShippedInputs::class.java.declaredFields.map { it.name.lowercase() }
        assertTrue(names.none { "force" in it || "debug" in it })
        val src = srcRoot().walkTopDown().filter { it.extension == "kt" && "callswitch" in it.path }.joinToString { it.readText() }
        assertFalse(src.contains("isDebugForceWifiRoute"))
    }

    // ---- the one exempt class (F1) ----

    private fun srcRoot() = listOf(File("src/main/java"), File("app/src/main/java")).first { it.exists() }

    @Test fun `only ShippedMicClearance reads the maker in the route and switch code`() {
        val readers = srcRoot().walkTopDown().filter { it.extension == "kt" && ("callswitch" in it.path || it.name == "CallSourceSwitch.kt") }
            .filter { f -> f.readText().lines().any { l -> !l.trimStart().startsWith("*") && !l.trimStart().startsWith("//") && (l.contains("Build.MANUFACTURER") || l.contains("Build.BRAND") || l.contains("Build.MODEL") || l.contains("isSamsung")) && !l.trimStart().startsWith("/*") } }
            .map { it.name }.toList()
        assertEquals(listOf("ShippedMicClearance.kt"), readers)
    }

    // ---- K3 ----

    private class Ports(val proven: Boolean? = true, val before: Boolean? = false, val open: Boolean = true, val after: Boolean? = false) : MicNearPorts {
        val calls = mutableListOf<String>()
        override fun releaseVoiceCall() { calls += "releaseVc" }
        override fun proveReleased(): Boolean? { calls += "prove"; return proven }
        override fun otherClientWouldBeMuted(): Boolean? { calls += "before"; return before }
        override fun openMic(): Boolean { calls += "openMic"; return open }
        override fun anotherClientSilencedAfterOpen(): Boolean? { calls += "after"; return after }
        override fun releaseMic() { calls += "releaseMic" }
        override fun clearBuildMark() { calls += "clearMark" }
    }

    @Test fun `a build that is not cleared touches nothing and declares NO_SIDE_NO_MIC`() {
        val p = Ports(); val o = MicNearRun(p).run(cleared = false) as MicNearOutcome.Declared
        assertEquals(RouteReason.NO_SIDE_NO_MIC, o.reason); assertTrue(p.calls.isEmpty())
    }

    @Test fun `unproven or unknown release opens zero microphones`() {
        for (proof in listOf(false, null)) {
            val p = Ports(proven = proof); val o = MicNearRun(p).run(true) as MicNearOutcome.Declared
            assertEquals(RouteReason.RELEASE_UNPROVEN, o.reason); assertEquals(0, o.micOpens); assertFalse(p.calls.contains("openMic"))
        }
    }

    @Test fun `another client that would be muted, or an unreadable read, opens nothing and declares MIX_WOULD_MUTE_USER`() {
        for (b in listOf(true, null)) {
            val p = Ports(before = b); val o = MicNearRun(p).run(true) as MicNearOutcome.Declared
            assertEquals(RouteReason.MIX_WOULD_MUTE_USER, o.reason); assertFalse(p.calls.contains("openMic"))
        }
    }

    @Test fun `a client silenced after the open releases the microphone, clears the mark and declares`() {
        for (a in listOf(true, null)) {
            val p = Ports(after = a); val o = MicNearRun(p).run(true) as MicNearOutcome.Declared
            assertEquals(RouteReason.MIX_WOULD_MUTE_USER, o.reason); assertEquals(1, o.micOpens)
            assertEquals(listOf("releaseVc", "prove", "before", "openMic", "after", "releaseMic", "clearMark"), p.calls)
        }
    }

    @Test fun `a cleared, proven, harmless run opens the microphone once`() {
        val p = Ports(); assertTrue(MicNearRun(p).run(true) is MicNearOutcome.Opened)
        assertEquals(1, p.calls.count { it == "openMic" }); assertFalse(p.calls.contains("releaseMic"))
    }

    @Test fun `a microphone that will not open is declared and never reported as opened`() {
        val o = MicNearRun(Ports(open = false)).run(true) as MicNearOutcome.Declared
        assertEquals(RouteReason.NO_SIDE_NO_MIC, o.reason)
    }
}
