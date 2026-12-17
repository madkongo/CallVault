/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.VoipCallCandidates.RawCap
import com.baba.callvault.server.VoipCallCandidates.Reflected
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G03-A §2.2 / §8: the recorder's candidates read, through a fake of every source. */
class VoipCallCandidatesTest {

    private val host = 2000
    private val vc = VoipCallCandidates.SOURCE_VOICE_COMMUNICATION

    private class FakeReads(
        var reflected: Reflected? = Reflected(emptyList(), emptyList(), null),
        var audio: String? = null,
        var telecom: String? = null,
        val stepMs: Long = 0,
    ) : VoipCallCandidates.Reads {
        var now = 0L
        val asked = mutableListOf<String>()
        override fun reflect(capMs: Long): Reflected? { asked += "reflect"; now += stepMs; return reflected }
        override fun audioDump(capMs: Long): String? { asked += "audio"; now += stepMs; return audio }
        override fun telecomDump(capMs: Long): String? { asked += "telecom"; now += stepMs; return telecom }
        override fun nowMs(): Long = now
    }

    @Test fun M5_pausedInputCannotConfirmRecovery() {
        val r = FakeReads(Reflected(listOf(RawCap(10370, vc, false, active = false)), listOf(10370), null))
        assertEquals("10370:VC:null", field(VoipCallCandidates.collect(emptySet(), false, host, r), "cap"))
    }

    private fun field(answer: String, key: String): String =
        answer.split(';').first { it.startsWith("$key=") }.substringAfter('=')

    @Test fun `the answer always starts with v1 and names every source`() {
        val a = VoipCallCandidates.collect(emptySet(), false, host, FakeReads())
        assertTrue(a, a.startsWith("v1;"))
        for (k in listOf("cap", "play", "mode", "tel", "filtered", "ms")) assertTrue("$k in $a", a.contains("$k="))
    }

    @Test fun `no excluded uid seen returns after one reflection pass`() {
        val r = FakeReads(Reflected(listOf(RawCap(10412, vc, false)), listOf(10412), 10395))
        val a = VoipCallCandidates.collect(setOf(10500), false, host, r)
        assertEquals(listOf("reflect"), r.asked)
        assertEquals("10412:VC:false", field(a, "cap"))
        assertEquals("10412", field(a, "play"))
        assertEquals("10395", field(a, "mode"))
        assertEquals("not-read", field(a, "tel"))
    }

    @Test fun `mode not readable by reflection and no skip possible says not-read, distinct from unread`() {
        val a = VoipCallCandidates.collect(setOf(10500), false, host, FakeReads(Reflected(emptyList(), emptyList(), null)))
        assertEquals("not-read", field(a, "mode"))
    }

    @Test fun `an excluded uid in CAP or PLAY reads the mode from the dump and Telecom`() {
        val r = FakeReads(
            Reflected(listOf(RawCap(10500, vc, false)), listOf(10500), null),
            audio = "  mAudioModeOwner: AudioModeInfo: mMode=MODE_IN_COMMUNICATION, mPid=1, mUid=10500\n",
            telecom = "  mCalls:\n  mCallAudioManager:\n",
        )
        val a = VoipCallCandidates.collect(setOf(10500), false, host, r)
        assertEquals(listOf("reflect", "audio", "telecom"), r.asked)
        assertEquals("10500", field(a, "mode"))
        assertEquals("empty", field(a, "tel"))
    }

    @Test fun `a platform mode owner is empty, a missing mode line is unread`() {
        val base = Reflected(listOf(RawCap(10500, vc, false)), listOf(10500), null)
        val platform = VoipCallCandidates.collect(setOf(10500), false, host,
            FakeReads(base, audio = "mAudioModeOwner: AudioModeInfo: mMode=MODE_IN_COMMUNICATION, mPid=1, mUid=1000\n", telecom = "  mCalls:\n"))
        assertEquals("empty", field(platform, "mode"))
        val missing = VoipCallCandidates.collect(setOf(10500), false, host, FakeReads(base, audio = "nothing here\n", telecom = "  mCalls:\n"))
        assertEquals("unread", field(missing, "mode"))
        val noDump = VoipCallCandidates.collect(setOf(10500), false, host, FakeReads(base, audio = null, telecom = "  mCalls:\n"))
        assertEquals("unread", field(noDump, "mode"))
    }

    @Test fun `a reflection pass that timed out is unread for every step-1 source`() {
        val a = VoipCallCandidates.collect(setOf(10500), false, host, FakeReads(reflected = null))
        assertEquals("unread", field(a, "cap"))
        assertEquals("unread", field(a, "play"))
        assertEquals("unread", field(a, "mode"))
    }

    @Test fun `an anonymised configuration (uid -1) is unread, never empty`() {
        val a = VoipCallCandidates.collect(emptySet(), false, host,
            FakeReads(Reflected(listOf(RawCap(-1, vc, null)), listOf(-1), null)))
        assertEquals("unread", field(a, "cap"))
        assertEquals("unread", field(a, "play"))
    }

    @Test fun `a missing getter is unread`() {
        val a = VoipCallCandidates.collect(emptySet(), false, host, FakeReads(Reflected(null, null, null)))
        assertEquals("unread", field(a, "cap"))
        assertEquals("unread", field(a, "play"))
    }

    @Test fun `hotword, echo reference, submix, recognition, platform and our own captures are dropped and counted`() {
        val caps = listOf(
            RawCap(10600, VoipCallCandidates.SOURCE_HOTWORD, null),
            RawCap(10601, VoipCallCandidates.SOURCE_ECHO_REFERENCE, null),
            RawCap(10602, VoipCallCandidates.SOURCE_REMOTE_SUBMIX, null),
            RawCap(10603, VoipCallCandidates.SOURCE_VOICE_RECOGNITION, null),
            RawCap(1000, vc, null),
            RawCap(host, vc, null),
            RawCap(10700, VoipCallCandidates.SOURCE_MIC, true),
        )
        val a = VoipCallCandidates.collect(emptySet(), false, host, FakeReads(Reflected(caps, listOf(1041, 10700), null)))
        assertEquals("10700:MIC:true", field(a, "cap"))
        assertEquals("10700", field(a, "play"))
        assertEquals("7", field(a, "filtered"))
    }

    @Test fun `only filtered captures read empty, not unread`() {
        val a = VoipCallCandidates.collect(emptySet(), false, host,
            FakeReads(Reflected(listOf(RawCap(10600, VoipCallCandidates.SOURCE_HOTWORD, null)), emptyList(), null)))
        assertEquals("empty", field(a, "cap"))
        assertEquals("empty", field(a, "play"))
    }

    @Test fun `an unreadable CAP with an excluded player falls back to the dump's recording lines`() {
        val dump = """
            mAudioModeOwner: AudioModeInfo: mMode=MODE_IN_COMMUNICATION, mPid=1, mUid=10500
              riid 12; active? true
              rec  source client=VOICE_COMMUNICATION -- uid:10500 -- pack:com.x
        """.trimIndent()
        val a = VoipCallCandidates.collect(setOf(10500), false, host,
            FakeReads(Reflected(null, listOf(10500), null), audio = dump, telecom = "  mCalls:\n"))
        assertEquals("10500:VC:null", field(a, "cap"))
    }

    @Test fun `readTelecom reads Telecom even when no skip is possible`() {
        val r = FakeReads(Reflected(emptyList(), emptyList(), null),
            telecom = "  mCalls:\n    [Call id=TC@1, state=ACTIVE, tpac=ComponentInfo{com.google.android.gm/x}, 1, UserHandle{0}, handle=tel:5551234]\n")
        val a = VoipCallCandidates.collect(emptySet(), true, host, r)
        assertEquals("com.google.android.gm", field(a, "tel"))
        assertFalse("the dump's number never crosses", a.contains("5551234") || a.contains("tel:"))
    }

    @Test fun `a Telecom dump in an unknown shape crosses as unread with the format flag`() {
        val a = VoipCallCandidates.collect(emptySet(), true, host,
            FakeReads(telecom = "  mCalls:\n    [Call id=TC@1, status=ACTIVE]\n"))
        assertEquals("unread:format", field(a, "tel"))
    }

    @Test fun `the total budget turns the remaining steps into unread without running them`() {
        val r = FakeReads(Reflected(listOf(RawCap(10500, vc, false)), listOf(10500), null), audio = "x", telecom = "  mCalls:\n", stepMs = 400)
        val a = VoipCallCandidates.collect(setOf(10500), false, host, r)
        // reflect 400 + audio 400 = 800 > 750: Telecom is not started.
        assertEquals(listOf("reflect", "audio"), r.asked)
        assertEquals("unread", field(a, "tel"))
        assertTrue(field(a, "ms").toLong() >= 750)
    }

    @Test fun `fault hooks force each capture state and the mode owner`() {
        val base = Reflected(listOf(RawCap(10412, vc, false)), listOf(10412), null)
        assertEquals("empty", field(VoipCallCandidates.collect(emptySet(), false, host, FakeReads(base), VoipCallCandidates.Faults(captureNone = true)), "cap"))
        assertEquals("unread", field(VoipCallCandidates.collect(emptySet(), false, host, FakeReads(base), VoipCallCandidates.Faults(captureUnread = true)), "cap"))
        assertEquals("10395", field(VoipCallCandidates.collect(emptySet(), false, host, FakeReads(base), VoipCallCandidates.Faults(modeOwner = 10395)), "mode"))
        val extra = VoipCallCandidates.collect(emptySet(), false, host, FakeReads(base),
            VoipCallCandidates.Faults(captureExtra = RawCap(10800, VoipCallCandidates.SOURCE_MIC, null)))
        assertEquals("10412:VC:false,10800:MIC:null", field(extra, "cap"))
    }

    @Test fun `a fault-forced excluded mode owner never makes the recorder read deeper on its own`() {
        val r = FakeReads(Reflected(listOf(RawCap(10412, vc, false)), listOf(10412), null))
        VoipCallCandidates.collect(setOf(10395), false, host, r, VoipCallCandidates.Faults(modeOwner = 10395))
        assertEquals(listOf("reflect"), r.asked)
    }

    @Test fun `the dump caps are the measured 400 ms, inside the 750 ms total and the app's 1000 ms cap`() {
        assertEquals(400L, VoipCallCandidates.DUMP_CAP_MS)
        assertEquals(400L, VoipCallCandidates.TELECOM_CAP_MS)
        assertTrue(VoipCallCandidates.REFLECT_CAP_MS + VoipCallCandidates.DUMP_CAP_MS <= VoipCallCandidates.TOTAL_BUDGET_MS)
        assertTrue(VoipCallCandidates.TOTAL_BUDGET_MS < com.baba.callvault.services.recording.VoipIdentityReader.READ_CAP_MS)
    }
}
