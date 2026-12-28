/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G03-A round 2: the coordinator's emulator captures of the test app's self-managed call (reports/e-g03a-fixtures.md;
 * fixtures/g03a, copied verbatim): `dumpsys telecom` and `dumpsys audio` on cv-a14 (SDK 34) and cv-a17 (SDK 37).
 * The test app's uid was 10194 on a14 and 10233 on a17.
 */
class SelfManagedFixturesTest {

    private fun fixture(name: String): String =
        requireNotNull(javaClass.classLoader?.getResource("g03a-fixtures/$name.txt")) { "missing fixture $name" }.readText()

    private val app = "com.baba.callvault.testapp.callsim"

    @Test fun `Telecom - the self-managed call is owned by the test app, DIALING on a14 and ACTIVE on a17, both live`() {
        val a14 = TelecomCalls.parse(fixture("cv-a14-telecom")).result as TelecomCalls.Result.Read
        assertEquals(listOf(TelecomCalls.Call(app, "DIALING", selfManaged = true, wifi = false)), a14.calls)
        val a17 = TelecomCalls.parse(fixture("cv-a17-telecom")).result as TelecomCalls.Result.Read
        assertEquals(listOf(TelecomCalls.Call(app, "ACTIVE", selfManaged = true, wifi = false)), a17.calls)
        assertTrue(fixture("cv-a14-telecom").contains("prop=[ self_mng]"))
    }

    private fun field(answer: String, key: String) = answer.split(';').first { it.startsWith("$key=") }.substringAfter('=')

    /** CAP and PLAY unreadable by reflection, so the dump answers for both (the recorder's fallback) and for the mode. */
    private fun fromDump(audio: String, excluded: Int): String {
        // PLAY unread by reflection: give the excluded uid as a player so the deep read runs.
        val reads = object : VoipCallCandidates.Reads {
            override fun reflect(capMs: Long) = VoipCallCandidates.Reflected(null, listOf(excluded), null)
            override fun audioDump(capMs: Long) = audio
            override fun telecomDump(capMs: Long): String? = null
            override fun nowMs() = 0L
        }
        return VoipCallCandidates.collect(setOf(excluded), false, 2000, reads)
    }

    @Test fun `audio a14 - the app owns the mode in the named format, and its VC capture comes from the dump`() {
        val a = fromDump(fixture("cv-a14-audio"), 10194)
        assertEquals("10194", field(a, "mode"))
        assertEquals("10194:VC:null", field(a, "cap"))
    }

    @Test fun `audio a17 - Telecom (uid 1000) owns the mode, printed as mMode=3, which reads as a neutral EMPTY`() {
        val a = fromDump(fixture("cv-a17-audio"), 10233)
        assertEquals("empty", field(a, "mode"))
        assertEquals("10233:VC:null", field(a, "cap"))
    }

    @Test fun `the SDK 37 numeric format with an app owner is that app, never empty`() {
        val line = "  mAudioModeOwner: AudioDeviceBroker\$AudioModeInfo[mMode=3, mPid=641, mUid=10233, mToken=android.os.Binder@ba7eed3]\n"
        assertEquals("10233", field(fromDump(line, 10233), "mode"))
        val normal = "  mAudioModeOwner: AudioDeviceBroker\$AudioModeInfo[mMode=0, mPid=641, mUid=10233, mToken=x]\n"
        assertEquals("empty", field(fromDump(normal, 10233), "mode"))
    }
}
