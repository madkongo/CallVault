/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.CallAppIdentity
import com.baba.callvault.services.recording.CallCandidatesAnswer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * madkongo/CallVault#101: HyperOS (POCO X5 Pro 5G, SDK 34, OS2.0.17.0) has no `mAudioModeOwner` line in `dumpsys audio`;
 * the mode owner is only in AudioService's `- Mode owner:` block (and AudioDeviceBroker prints a bare `mModeOwnerPid`).
 * The fixture is that block, captured during a ChatGPT voice call (uid 10198), Binder addresses zeroed.
 */
class HyperOsModeOwnerTest {

    private val chatgpt = 10198

    private fun fixture(name: String): String =
        requireNotNull(javaClass.classLoader?.getResource("g03a-fixtures/$name.txt")) { "missing fixture $name" }.readText()

    private fun field(answer: String, key: String) = answer.split(';').first { it.startsWith("$key=") }.substringAfter('=')

    /** The live call as the recorder saw it: the excluded app both captures (VC) and plays; the mode comes from the dump. */
    private fun collect(audio: String?, excluded: Int = chatgpt): String {
        val reads = object : VoipCallCandidates.Reads {
            override fun reflect(capMs: Long) = VoipCallCandidates.Reflected(
                listOf(VoipCallCandidates.RawCap(excluded, VoipCallCandidates.SOURCE_VOICE_COMMUNICATION, false)), listOf(excluded), null)
            override fun audioDump(capMs: Long) = audio
            override fun telecomDump(capMs: Long): String? = "  mCalls:\n"
            override fun nowMs() = 0L
        }
        return VoipCallCandidates.collect(setOf(excluded), false, 2000, reads)
    }

    @Test fun `HyperOS in-call dump - the mode owner block names the app's uid`() {
        assertEquals("10198", field(collect(fixture("hyperos-a14-in-call-audio")), "mode"))
    }

    @Test fun `HyperOS in-call dump - a switched-off app confirmed by capture, playback and mode is a skip`() {
        val answer = CallCandidatesAnswer.parse(collect(fixture("hyperos-a14-in-call-audio")))
        val verdict = CallAppIdentity.decide(answer, { uid ->
            if (uid == chatgpt) CallAppIdentity.UidApp.Pkg("com.openai.chatgpt") else CallAppIdentity.UidApp.NotCallApp
        }, setOf("com.openai.chatgpt"))
        assertEquals("com.openai.chatgpt", verdict.skipCandidate)
        assertNull(verdict.modeBlockedPkg)
    }

    @Test fun `HyperOS idle block (None) is empty, not unread`() {
        val idle = "Audio mode: \n- Requested mode = MODE_NORMAL\n- Actual mode = MODE_NORMAL\n- Mode owner: \n   None\n" +
            "- Mode owner stack: \n   Empty\n\n  mModeOwnerPid: 0\n"
        assertEquals("empty", field(collect(idle), "mode"))
    }

    @Test fun `a platform uid in the block is a neutral empty, as in the mAudioModeOwner format`() {
        val telecom = "- Mode owner: \n  - Mode: MODE_IN_COMMUNICATION\n  - Pid: 537\n  - Uid: 1000\n  - Package: com.android.server.telecom\n" +
            "- Mode owner stack: \n"
        assertEquals("empty", field(collect(telecom), "mode"))
    }

    @Test fun `the mAudioModeOwner line still wins when both are printed (upstream a14 fixture)`() {
        // cv-a14-audio's block names Telecom (1000) but its mAudioModeOwner line names the app (10194).
        assertEquals("10194", field(collect(fixture("cv-a14-audio"), excluded = 10194), "mode"))
    }

    @Test fun `neither format is still unread`() {
        assertEquals("unread", field(collect("nothing here\n"), "mode"))
        assertEquals("unread", field(collect("- Mode owner: \n  - Binder: x\n- Mode owner stack: \n"), "mode"))
    }
}
