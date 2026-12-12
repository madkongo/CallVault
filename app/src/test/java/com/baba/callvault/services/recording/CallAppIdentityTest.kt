/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.CallAppIdentity.Kind
import com.baba.callvault.services.recording.CallAppIdentity.UidApp
import com.baba.callvault.services.recording.CallCandidatesAnswer.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G03-A §2.2 / §8: every row of the identity table, read from the recorder's real answer text through
 * [CallCandidatesAnswer.parse], so a parser that drops a field cannot hide behind a hand-made value.
 */
class CallAppIdentityTest {

    private val devyce = 10412
    private val teams = 10395
    private val whatsapp = 10200
    private val recorderApp = 10800
    private val systemUi = 10314

    private val apps = mapOf(
        devyce to UidApp.Pkg("io.devyce.client"),
        teams to UidApp.Pkg("com.microsoft.teams"),
        whatsapp to UidApp.Pkg("com.whatsapp"),
        recorderApp to UidApp.Pkg("com.example.recorder"),
        systemUi to UidApp.NotCallApp,
    )

    private fun decide(answer: String?, excluded: Set<String> = emptySet()) =
        CallAppIdentity.decide(CallCandidatesAnswer.parse(answer), { apps[it] ?: UidApp.Unknown }, excluded)

    private fun ans(cap: String, play: String, mode: String = "empty", tel: String = "not-read") =
        "v1;cap=$cap;play=$play;mode=$mode;tel=$tel;filtered=0;ms=3"

    // ---- the parser ----

    @Test fun `an empty, null or foreign reply is UNKNOWN with every source unread (old recorder)`() {
        for (reply in listOf(null, "", "   ", "garbage", "v2;cap=empty")) {
            val p = CallCandidatesAnswer.parse(reply)
            assertTrue(reply.toString(), p.unknown)
            assertEquals(State.UNREAD, p.capState)
            assertEquals(Kind.UNKNOWN, decide(reply).identity.kind)
        }
    }

    @Test fun `the parser reads every source state`() {
        val p = CallCandidatesAnswer.parse("v1;cap=10412:VC:false,10800:MIC:null;play=10412;mode=not-read;tel=unread:format;filtered=2;ms=7")
        assertFalse(p.unknown)
        assertEquals(State.READ, p.capState)
        assertEquals(listOf(CallCandidatesAnswer.Cap(10412, "VC", false), CallCandidatesAnswer.Cap(10800, "MIC", null)), p.caps)
        assertEquals(listOf(10412), p.players)
        assertEquals(State.NOT_READ, p.modeState)
        assertEquals(State.UNREAD, p.telState)
        assertTrue(p.telFormatMismatch)
        assertEquals(2, p.filtered)
        assertEquals(7L, p.recorderMs)
    }

    @Test fun `a garbled field is unread, not empty`() {
        val p = CallCandidatesAnswer.parse("v1;cap=10412:VC;play=abc;mode=xyz;tel=empty;filtered=0;ms=1")
        assertEquals(State.UNREAD, p.capState)
        assertEquals(State.UNREAD, p.playState)
        assertEquals(State.UNREAD, p.modeState)
        assertEquals(State.EMPTY, p.telState)
    }

    // ---- the table ----

    @Test fun `VC capture and player of one app, mode empty or the same app or unread, is CONFIRMED`() {
        for (mode in listOf("empty", "$whatsapp", "unread")) {
            val v = decide(ans("$whatsapp:VC:false", "$whatsapp", mode))
            assertEquals(mode, Kind.CONFIRMED, v.identity.kind)
            assertEquals("com.whatsapp", v.identity.label?.pkg)
        }
    }

    @Test fun `the #450 shape - Devyce owns capture and playback while Teams owns the mode - is DISAGREE, recorded as Devyce`() {
        val v = decide(ans("$devyce:VC:false", "$devyce", "$teams"), excluded = setOf("com.microsoft.teams"))
        assertEquals(Kind.DISAGREE, v.identity.kind)
        assertEquals("mode", v.identity.why)
        assertEquals("io.devyce.client", v.identity.label?.pkg)
        assertFalse("Teams being switched off can never skip a Devyce call", v.isSkipCandidate)
        assertTrue(v.summary, v.summary.contains("io.devyce.client") && v.summary.contains("com.microsoft.teams") && v.summary.contains("DISAGREE"))
    }

    @Test fun `even with Devyce itself excluded the #450 shape records, because the sources disagree`() {
        val v = decide(ans("$devyce:VC:false", "$devyce", "$teams"), excluded = setOf("io.devyce.client"))
        assertFalse(v.isSkipCandidate)
    }

    @Test fun `CONFIRMED excluded app with mode read is a skip candidate`() {
        for (mode in listOf("empty", "$teams")) {
            val v = decide(ans("$teams:VC:false", "$teams", mode), excluded = setOf("com.microsoft.teams"))
            assertEquals("com.microsoft.teams", v.skipCandidate)
        }
    }

    @Test fun `CONFIRMED excluded app with the mode unread or not read is never a skip candidate`() {
        for (mode in listOf("unread", "not-read")) {
            val v = decide(ans("$teams:VC:false", "$teams", mode), excluded = setOf("com.microsoft.teams"))
            assertNull(mode, v.skipCandidate)
        }
    }

    @Test fun `a Telecom call of another app turns CONFIRMED into DISAGREE, unread or empty Telecom does not block`() {
        val other = decide(ans("$teams:VC:false", "$teams", "empty", tel = "com.android.phone"), excluded = setOf("com.microsoft.teams"))
        assertEquals(Kind.DISAGREE, other.identity.kind)
        assertNull(other.skipCandidate)
        for (tel in listOf("unread", "empty", "not-read", "com.microsoft.teams")) {
            assertEquals(tel, "com.microsoft.teams", decide(ans("$teams:VC:false", "$teams", "empty", tel), setOf("com.microsoft.teams")).skipCandidate)
        }
    }

    @Test fun `VC capture of P and a player of another app is DISAGREE labelled P`() {
        val v = decide(ans("$devyce:VC:false", "$teams"), excluded = setOf("com.microsoft.teams"))
        assertEquals(Kind.DISAGREE, v.identity.kind)
        assertEquals("io.devyce.client", v.identity.label?.pkg)
        assertTrue(v.nonExcludedSeen)
    }

    @Test fun `VC capture with no readable player is CAPTURE_ONLY, labelled, never a skip`() {
        for (play in listOf("empty", "unread")) {
            val v = decide(ans("$teams:VC:false", play), excluded = setOf("com.microsoft.teams"))
            assertEquals(Kind.CAPTURE_ONLY, v.identity.kind)
            assertEquals("com.microsoft.teams", v.identity.label?.pkg)
            assertNull(v.skipCandidate)
        }
    }

    @Test fun `two VC captures is DISAGREE, labelled after the one also playing`() {
        val v = decide(ans("$devyce:VC:false,$teams:VC:false", "$devyce"))
        assertEquals(Kind.DISAGREE, v.identity.kind)
        assertEquals("io.devyce.client", v.identity.label?.pkg)
        val none = decide(ans("$devyce:VC:false,$teams:VC:false", "empty"))
        assertNull(none.identity.label)
    }

    @Test fun `a player alone is PLAYBACK_ONLY and never names the file`() {
        for (cap in listOf("empty", "unread")) {
            val v = decide(ans(cap, "$teams"), excluded = setOf("com.microsoft.teams"))
            assertEquals(Kind.PLAYBACK_ONLY, v.identity.kind)
            assertNull(v.identity.label)
            assertNull(v.skipCandidate)
        }
    }

    @Test fun `nothing yet (Telegram's track not up) is PENDING, unnamed`() {
        val v = decide(ans("empty", "empty", "$teams"))
        assertEquals(Kind.PENDING, v.identity.kind)
        assertNull(v.identity.label)
    }

    @Test fun `a MIC-only capture of an excluded app is never CONFIRMED and is listed (H1)`() {
        val v = decide(ans("$recorderApp:MIC:false", "$whatsapp"), excluded = setOf("com.example.recorder"))
        assertEquals(Kind.PLAYBACK_ONLY, v.identity.kind)
        assertNull(v.skipCandidate)
        assertTrue(v.summary, v.summary.contains("com.example.recorder MIC"))
        val withVc = decide(ans("$whatsapp:VC:false,$recorderApp:MIC:false", "$whatsapp"), excluded = setOf("com.example.recorder"))
        assertEquals(Kind.CONFIRMED, withVc.identity.kind)
        assertEquals("com.whatsapp", withVc.identity.label?.pkg)
    }

    @Test fun `System UI and other non-call apps are left out`() {
        val v = decide(ans("$whatsapp:VC:false,$systemUi:VC:false", "$whatsapp,$systemUi"))
        assertEquals(Kind.CONFIRMED, v.identity.kind)
    }

    @Test fun `an uid with no visible package is somebody, never excluded`() {
        val v = decide(ans("10999:VC:false", "10999"), excluded = setOf("com.microsoft.teams"))
        assertEquals(Kind.CONFIRMED, v.identity.kind)
        assertNull(v.skipCandidate)
        assertTrue(v.nonExcludedSeen)
    }

    @Test fun `an unreadable CAP is flagged for the readability counter`() {
        assertTrue(decide(ans("unread", "unread")).capUnread)
        assertTrue(decide(null).capUnread)
        assertFalse(decide(ans("empty", "empty")).capUnread)
    }

    @Test fun `a lingering Teams track then a Devyce call - first read a skip candidate, the next not`() {
        val r1 = decide(ans("$teams:VC:false", "$teams", "$teams"), setOf("com.microsoft.teams"))
        assertEquals("com.microsoft.teams", r1.skipCandidate)
        val r2 = decide(ans("$teams:VC:false,$devyce:VC:false", "$teams,$devyce", "$teams"), setOf("com.microsoft.teams"))
        assertNull(r2.skipCandidate)
        assertTrue(r2.nonExcludedSeen)
        val r3 = decide(ans("$devyce:VC:false", "$devyce", "$devyce"), setOf("com.microsoft.teams"))
        assertEquals(Kind.CONFIRMED, r3.identity.kind)
        assertEquals("io.devyce.client", r3.identity.label?.pkg)
    }

    @Test fun `the summary carries no caller and says every source state`() {
        val v = decide(ans("$devyce:VC:false", "$devyce", "not-read", "unread"))
        assertTrue(v.summary, v.summary.startsWith("cap=[10412 io.devyce.client VC] play=[10412 io.devyce.client] mode=not-read tel=unread"))
    }
}
