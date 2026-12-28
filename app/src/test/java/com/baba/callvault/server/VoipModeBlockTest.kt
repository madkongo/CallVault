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
import com.baba.callvault.services.recording.CallAppIdentity
import com.baba.callvault.services.recording.CallCandidatesAnswer
import org.junit.Assert.assertEquals
import org.junit.Test

class VoipModeBlockTest {
    private val messages = mutableListOf<String>()
    private val log = VoipCallCandidates.ModeBlockLog { messages.add(it) }

    // GH #101, POCO X5 Pro. The requester repeats the fields of the current owner.
    private val active = """
        Audio mode:
        - Requested mode = MODE_IN_COMMUNICATION
        - Actual mode = MODE_IN_COMMUNICATION
        - Mode owner:
          - Mode: MODE_IN_COMMUNICATION
          - Binder: android.os.BinderProxy@…
          - Pid: 27022
          - Uid: 10198
          - Package: com.openai.chatgpt
          - Privileged: false
          - Active: true
            Playback active: false
            Recording active: true
          - update time: 12-17 14:33:15:673
        - Mode owner stack:
          Requester # 1:
          - Mode: MODE_IN_COMMUNICATION
          - Pid: 27022
          - Uid: 10198
          - Package: com.openai.chatgpt
          …
    """.trimIndent()

    private fun candidates(dump: String): CallCandidatesAnswer.Parsed {
        val reads = object : VoipCallCandidates.Reads {
            override val modeBlockLog = log
            override fun reflect(capMs: Long) = Reflected(
                listOf(RawCap(10198, VoipCallCandidates.SOURCE_VOICE_COMMUNICATION, false)), listOf(10198), null,
            )
            override fun audioDump(capMs: Long) = dump
            override fun telecomDump(capMs: Long) = "  mCalls:\n"
            override fun nowMs() = 0L
        }
        return CallCandidatesAnswer.parse(VoipCallCandidates.collect(setOf(10198), false, 2000, reads))
    }

    @Test fun M1_activeOwner() {
        val result = candidates(active)
        assertEquals(CallCandidatesAnswer.State.READ, result.modeState)
        assertEquals(10198, result.modeUid)
    }

    @Test fun M1_excludedAppIsSkipCandidate() {
        val pkg = "com.openai.chatgpt"
        val verdict = CallAppIdentity.decide(candidates(active), { uid ->
            if (uid == 10198) CallAppIdentity.UidApp.Pkg(pkg) else CallAppIdentity.UidApp.Unknown
        }, setOf(pkg))
        assertEquals(pkg, verdict.skipCandidate)
    }

    @Test fun M1_idleOwner() {
        val idle = "- Mode owner: \n  None\n- Mode owner stack: \n  Empty"
        assertEquals(CallCandidatesAnswer.State.EMPTY, candidates(idle).modeState)
    }

    @Test fun M1_otherModeAndPlatformOwnerAreEmpty() {
        assertEquals(CallCandidatesAnswer.State.EMPTY, candidates(active.replace("MODE_IN_COMMUNICATION", "MODE_NORMAL")).modeState)
        assertEquals(CallCandidatesAnswer.State.EMPTY, candidates(active.replace("10198", "9999")).modeState)
        assertEquals(10000, candidates(active.replace("10198", "10000")).modeUid)
    }

    @Test fun M2_legacyLineWinsEvenWhenMalformed() {
        val line = "mAudioModeOwner: AudioModeInfo: mMode=MODE_IN_COMMUNICATION, mPid=1, mUid=10500"
        assertEquals(10500, candidates("$active\n$line").modeUid)
        assertEquals(CallCandidatesAnswer.State.UNREAD, candidates("$active\nmAudioModeOwner: ?").modeState)
        assertEquals(emptyList<String>(), messages)
    }

    @Test fun M3_neverBorrowStackUid() {
        val missing = active.replaceFirst("- Uid: 10198", "- Pid: 10198")
        assertEquals(CallCandidatesAnswer.State.UNREAD, candidates(missing).modeState)
        assertEquals(CallCandidatesAnswer.State.UNREAD, candidates(active.replaceFirst("10198", "10198x")).modeState)
        assertEquals(CallCandidatesAnswer.State.UNREAD, candidates(active.substringBefore("- Mode owner stack:")).modeState)
    }

    @Test fun M4_quirkOncePerProcess() {
        repeat(3) { candidates(active) }
        assertEquals(listOf("QUIRK mode owner read from the Mode owner block"), messages)
    }
}
