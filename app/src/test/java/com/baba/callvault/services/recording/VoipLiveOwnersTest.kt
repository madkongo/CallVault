/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.os.DeadObjectException
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.services.recording.VoipLiveOwners.Read
import com.baba.callvault.services.recording.VoipLiveOwners.Why
import com.baba.callvault.services.recording.VoipOwnersReader.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #579: the judge asks the recorder's live audio lists first ([VoipLiveOwners]) and takes `dumpsys audio` only when they
 * are unread ([VoipOwnersReader]). UNREAD is never read as EMPTY: an unread side sends the judge to the dump.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipLiveOwnersTest {

    private val line = 10_321

    private fun read(answer: String?) = VoipLiveOwners.read(CallCandidatesAnswer.parse(answer))

    private fun answered(answer: String?): VoipNormalModePolicy.Owners = (read(answer) as Read.Answered).owners

    @Test
    fun `a read pair becomes the same players and recorders the dump would list`() {
        val owners = answered("v1;cap=$line:VC:false,10400:MIC:null;play=$line;mode=not-read;tel=not-read;filtered=0;ms=3")
        assertEquals(listOf(line), owners.players.map { it.uid })
        assertTrue(owners.players.all { it.usage == "USAGE_VOICE_COMMUNICATION" })
        assertEquals(listOf(line to "VOICE_COMMUNICATION", 10_400 to "MIC"), owners.recorders.map { it.uid to it.source })
        assertEquals(setOf("pkg"), VoipNormalModePolicy.voicePlayerPackages(owners) { listOf("pkg") })
        assertEquals("only the voice-communication capture is a voice recorder", setOf("pkg"),
            VoipNormalModePolicy.voiceRecorderPackages(owners.copy(recorders = owners.recorders.take(1))) { listOf("pkg") })
        assertEquals(emptySet<String>(), VoipNormalModePolicy.voiceRecorderPackages(owners.copy(recorders = owners.recorders.drop(1))) { listOf("pkg") })
    }

    @Test
    fun `an empty list is an answer, not a failure`() {
        val owners = answered("v1;cap=empty;play=empty;mode=not-read;tel=not-read;filtered=2;ms=3")
        assertTrue(owners.players.isEmpty())
        assertTrue(owners.recorders.isEmpty())
        // One side empty, the other read: still an answer.
        assertTrue(read("v1;cap=$line:VC:false;play=empty;mode=not-read;tel=not-read;filtered=0;ms=3") is Read.Answered)
    }

    @Test
    fun `unread sides go to the dump, and say which side`() {
        val sdk30 = "v1;cap=unread;play=unread;mode=not-read;tel=not-read;filtered=0;ms=3"
        assertEquals(Read.Unread(Why.BOTH_UNREAD, remember = true), read(sdk30))
        assertEquals(Read.Unread(Why.PLAYERS_UNREAD, remember = true), read("v1;cap=$line:VC:false;play=unread;mode=not-read;tel=not-read;filtered=0;ms=3"))
        assertEquals(Read.Unread(Why.RECORDING_UNREAD, remember = true), read("v1;cap=unread;play=$line;mode=not-read;tel=not-read;filtered=0;ms=3"))
        // A source the recorder had no reason to read says nothing either way.
        assertEquals(Read.Unread(Why.BOTH_UNREAD, remember = true), read("v1;cap=not-read;play=not-read;mode=not-read;tel=not-read;filtered=0;ms=3"))
    }

    @Test
    fun `an old recorder's empty or garbled reply is unread for good, a reflection timeout is not remembered`() {
        for (reply in listOf("", "  ", "garbage", "v2;cap=empty;play=empty")) {
            assertEquals(reply, Read.Unread(Why.UNKNOWN_ANSWER, remember = true), read(reply))
        }
        // Everything unread AND the mode unread too: the reflection pass itself timed out, so a later one may read.
        assertEquals(Read.Unread(Why.BOTH_UNREAD, remember = false), read("v1;cap=unread;play=unread;mode=unread;tel=unread;filtered=0;ms=100"))
    }

    @Test
    fun `one item that does not parse makes the whole side unread, never a shorter list`() {
        assertEquals(Read.Unread(Why.PLAYERS_UNREAD, remember = true), read("v1;cap=$line:VC:false;play=$line,x;mode=not-read;tel=not-read;filtered=0;ms=3"))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipOwnersReaderTest {

    private val dump = "  AudioPlaybackConfiguration piid:1 type:android.media.AudioTrack u/pid:10321/4242 state:started " +
        "attr:AudioAttributes: usage=USAGE_VOICE_COMMUNICATION content=CONTENT_TYPE_SPEECH flags=0x800\n" +
        "  riid 1; active? true\n    rec ... source client=VOICE_COMMUNICATION -- uid:10321 -- pack:jp.naver.line.android -- session:1\n"
    private val live = "v1;cap=10321:VC:false;play=10321;mode=not-read;tel=not-read;filtered=0;ms=3"

    private class Host(val liveReply: () -> String?, val dumpReply: () -> String?) : IRecorderService.Default() {
        var liveCalls = 0
        var dumpCalls = 0
        override fun voipCallCandidates(excludedUids: IntArray?, readTelecom: Boolean): String? { liveCalls++; return liveReply() }
        override fun diagnosticDump(key: String?, arg: String?): String? { dumpCalls++; return dumpReply() }
    }

    @Before fun setUp() = BoundedCall.forgetForTest()

    @Test
    fun `a live answer is used and no dump is run`() {
        val host = Host({ live }, { dump })
        val r = VoipOwnersReader.read(host, skipLive = false)
        assertEquals(Source.Live, r.source)
        assertEquals(listOf(10_321), r.owners!!.players.map { it.uid })
        assertEquals(0, host.dumpCalls)
        assertFalse(r.binderThrew)
    }

    @Test
    fun `an unread live read falls back to the dump and asks that binder not to try again`() {
        val host = Host({ "v1;cap=unread;play=unread;mode=not-read;tel=not-read;filtered=0;ms=3" }, { dump })
        val r = VoipOwnersReader.read(host, skipLive = false)
        assertEquals(Source.Dump(Why.BOTH_UNREAD), r.source)
        assertTrue(r.rememberUnread)
        assertEquals(1, host.dumpCalls)
        assertEquals(listOf(10_321), r.owners!!.players.map { it.uid })
    }

    @Test
    fun `a binder already known to be unread goes straight to the dump with the old reason`() {
        val host = Host({ live }, { dump })
        val r = VoipOwnersReader.read(host, skipLive = true, rememberedWhy = Why.PLAYERS_UNREAD)
        assertEquals(0, host.liveCalls)
        assertEquals(Source.Dump(Why.PLAYERS_UNREAD), r.source)
    }

    @Test
    fun `an old recorder's empty reply and a recoverable live failure or null reply take the dump, and only the first is remembered`() {
        val old = VoipOwnersReader.read(Host({ "" }, { dump }), skipLive = false)
        assertEquals(Source.Dump(Why.UNKNOWN_ANSWER), old.source)
        assertTrue(old.rememberUnread)
        val host = Host({ throw IllegalStateException() }, { dump })
        val threw = VoipOwnersReader.read(host, skipLive = false)
        assertFalse(threw.dead)
        assertEquals(1, host.dumpCalls)
        assertEquals(Source.Dump(Why.NOT_ANSWERED), threw.source)
        assertFalse(threw.rememberUnread)
        assertEquals(listOf(10_321), threw.owners!!.players.map { it.uid })
        val none = VoipOwnersReader.read(Host({ null }, { dump }), skipLive = false)
        assertEquals(Source.Dump(Why.NOT_ANSWERED), none.source)
        assertFalse(none.rememberUnread)
    }

    @Test
    fun `a dead live binder returns no owners and never attempts a dump`() {
        val host = Host({ throw DeadObjectException() }, { dump })
        val result = VoipOwnersReader.read(host, skipLive = false)
        assertTrue(result.dead)
        assertNull(result.owners)
        assertNull(result.dump)
        assertEquals(0, host.dumpCalls)
    }

    @Test
    fun `a dump that throws is a binder throw, a dump that gives nothing is no answer`() {
        val threw = VoipOwnersReader.read(Host({ "" }, { throw DeadObjectException() }), skipLive = true, rememberedWhy = Why.UNKNOWN_ANSWER)
        assertNull(threw.owners)
        assertTrue(threw.binderThrew)
        val none = VoipOwnersReader.read(Host({ "" }, { null }), skipLive = true, rememberedWhy = Why.UNKNOWN_ANSWER)
        assertNull(none.owners)
        assertFalse(none.binderThrew)
    }

    @Test
    fun `a live read that throws leaves a trace line with the closed name only, and a live answer carries the excluded count`() {
        val lines = mutableListOf<String>()
        VoipOwnersReader.read(Host({ throw DeadObjectException() }, { dump }), skipLive = false, trace = { lines += it.render() })
        assertTrue(lines.toString(), lines.any { it.contains("cv-judge-live-read") })
        val answered = VoipOwnersReader.read(Host({ "v1;cap=10321:VC:false;play=10321;mode=not-read;tel=not-read;filtered=3;ms=3" }, { dump }), skipLive = false)
        assertEquals(3, answered.excluded)
        assertNull("a dump answer has no excluded count", VoipOwnersReader.read(Host({ "" }, { dump }), skipLive = false).excluded)
    }
}
