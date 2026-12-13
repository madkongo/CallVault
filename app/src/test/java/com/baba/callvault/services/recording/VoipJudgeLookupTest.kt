/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import android.os.DeadObjectException
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.voip.VoipCallApps
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.services.recording.VoipLiveOwners.Why
import com.baba.callvault.services.recording.VoipNormalModePolicy.LookupKind
import com.baba.callvault.services.recording.VoipOwnersReader.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** BabApps #579 round 2: what a lookup is called for the pacer, and what one candidate remembers across its judges. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipJudgeLookupTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val dump = "  AudioPlaybackConfiguration piid:1 type:android.media.AudioTrack u/pid:10321/4242 state:started " +
        "attr:AudioAttributes: usage=USAGE_VOICE_COMMUNICATION content=CONTENT_TYPE_SPEECH flags=0x800\n"
    private val live = "v1;cap=10321:VC:false;play=10321;mode=not-read;tel=not-read;filtered=0;ms=3"

    private class Host(val liveReply: () -> String?, val dumpReply: () -> String?) : IRecorderService.Default() {
        override fun voipCallCandidates(excludedUids: IntArray?, readTelecom: Boolean): String? = liveReply()
        override fun diagnosticDump(key: String?, arg: String?): String? = dumpReply()
    }

    @Before fun setUp() {
        BoundedCall.forgetForTest()
        shadowOf(app.packageManager).setPackagesForUid(10321, "jp.naver.line.android")
    }

    private fun kindOf(host: Host, skipLive: Boolean = true) =
        VoipJudgeLookup.lookup(app, host, if (skipLive) Why.UNKNOWN_ANSWER else null, true, false).note.kind

    @Test
    fun `a lookup that gave no answer, however it failed, is a no-answer lookup and not a dump answer`() {
        assertEquals(LookupKind.DUMP_NO_ANSWER, kindOf(Host({ "" }, { null })))                       // the dump timed out or failed
        assertEquals(LookupKind.BINDER_THREW, kindOf(Host({ "" }, { throw DeadObjectException() })))   // the binder threw
        assertEquals(LookupKind.DUMP, kindOf(Host({ "" }, { dump })))
        assertEquals(LookupKind.LIVE, kindOf(Host({ live }, { null }), skipLive = false))
    }

    @Test
    fun `a live answer with no voice player says how many owners the recorder left out, an answer with both sides does not`() {
        val noPlayer = VoipJudgeLookup.lookup(app, Host({ "v1;cap=10321:VC:false;play=empty;mode=not-read;tel=not-read;filtered=2;ms=3" }, { null }), null, true, false)
        assertTrue(noPlayer.line().render(), noPlayer.line().render().contains("left out 2"))
        val both = VoipJudgeLookup.lookup(app, Host({ "v1;cap=10321:VC:false;play=10321;mode=not-read;tel=not-read;filtered=2;ms=3" }, { null }), null, true, false)
        assertFalse(both.line().render(), both.line().render().contains("left out"))
    }

    @Test
    fun `an unproven pair is counted only when the lookup is asked to`() {
        val players = setOf("com.example.voiceroom")
        val host = Host({ "" }, { dump })
        VoipNormalModeEvidence.read(app, app.packageManager, players, players, true, host, false, noteUnproven = false)
        assertTrue(VoipCallApps.pairsSeen(app).isEmpty())
        val evidence = VoipNormalModeEvidence.read(app, app.packageManager, players, players, true, host, false, noteUnproven = true)
        assertEquals(1, VoipCallApps.pairsSeen(app).single().count)
        assertTrue("the evidence says it counted", evidence.notedPair)
        assertFalse(VoipNormalModeEvidence.read(app, app.packageManager, players, players, true, host, false, noteUnproven = false).notedPair)
    }

    @Test
    fun `a candidate writes its source line for the 1st, 2nd, 4th, 8th change, not for every flip`() {
        val memo = VoipJudgeLookup.CandidateMemo()
        val a = Source.Live
        val b = Source.Dump(Why.NOT_ANSWERED)
        var written = 0
        repeat(20) { n -> if (memo.admitSource(if (n % 2 == 0) a else b)) written++ }
        assertEquals("changes 1, 2, 4, 8, 16 of 20", 5, written)
        assertFalse("the same source again is not a change", memo.admitSource(b))
        memo.reset()
        assertTrue("a new candidate starts over", memo.admitSource(a))
    }

    @Test
    fun `a candidate counts its unproven pair once, a new candidate counts again`() {
        val memo = VoipJudgeLookup.CandidateMemo()
        assertTrue(memo.mayNotePair())
        memo.pairWasNoted(VoipNormalModeEvidence({ VoipCallApps.Standing.NONE }, VoipNormalModePolicy.TelecomReading.NotNeeded, notedPair = false))
        assertTrue("a judge that counted nothing leaves it open", memo.mayNotePair())
        memo.pairWasNoted(VoipNormalModeEvidence({ VoipCallApps.Standing.NONE }, VoipNormalModePolicy.TelecomReading.NotNeeded, notedPair = true))
        assertFalse(memo.mayNotePair())
        memo.reset()
        assertTrue(memo.mayNotePair())
    }

    @Test
    fun `the live trace gate admits the 1st, 2nd, 4th, 8th event`() {
        val gate = VoipJudgeLookup.TraceGate()
        assertEquals(listOf(1, 2, 4, 8, 16, 32), (1..40).filter { gate.admit() })
    }
}
