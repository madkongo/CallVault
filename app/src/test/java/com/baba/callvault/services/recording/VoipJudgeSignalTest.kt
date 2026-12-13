/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.VoipJudgeSignal.Sig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #579 round 3: the signal the judge is pulled by. The fixtures are the REAL toString lines of an app's own call-voice track from
 * the emulator probe (SDK 30 to 37): the format differs on every few releases, so the parser is pinned on all of them.
 */
class VoipJudgeSignalTest {

    private val attr = "type:unknown u/pid:-1/-1 state:started attr:AudioAttributes: usage=USAGE_VOICE_COMMUNICATION content=CONTENT_TYPE_SPEECH"
    private val sdk30 = "AudioPlaybackConfiguration piid:31 $attr flags=0x800 tags= bundle=null"
    private val sdk31 = "AudioPlaybackConfiguration piid:47 deviceId:0 $attr flags=0x800 tags= bundle=null sessionId:0"
    private val sdk31Routed = sdk31.replace("deviceId:0", "deviceId:2")
    private val sdk33 = "AudioPlaybackConfiguration piid:63 deviceId:0 $attr flags=0x800 tags= bundle=null sessionId:0"
    private val sdk34 = "AudioPlaybackConfiguration piid:87 deviceId:0 $attr flags=0x800 tags= bundle=null sessionId:0 mutedState:none  FormatInfo{isSpatialized=false, channelMask=0x0, sampleRate=0}"
    private val sdk35 = sdk34.replace("piid:87", "piid:71")
    private val sdk36 = "AudioPlaybackConfiguration piid:71 deviceIds:[] $attr flags=0x800 tags= bundle=null sessionId:0 mutedState:none  FormatInfo{isSpatialized=false, channelMask=0x0, sampleRate=0}"
    private val sdk37 = "AudioPlaybackConfiguration piid:31 deviceIds:[] $attr flags=0x800(FLAG_MUTE_HAPTIC)  tags= bundle=null sessionId:0 mutedState:none  FormatInfo{isSpatialized=false, channelMask=0x0, sampleRate=0}"

    @Test
    fun `the piid and the live state are read from the toString of every SDK from 30 to 37`() {
        val expected = mapOf(sdk30 to 31, sdk31 to 47, sdk33 to 63, sdk34 to 87, sdk35 to 71, sdk36 to 71, sdk37 to 31)
        for ((text, piid) in expected) {
            val read = VoipJudgeSignal.readPlayer(text)
            assertEquals(text, piid, read.piid)
            assertTrue(text, read.live)
        }
    }

    @Test
    fun `a config whose state word is a known non-playing word is not live, one with no state token is`() {
        for (state in listOf("idle", "paused", "stopped", "released")) {
            assertFalse(state, VoipJudgeSignal.readPlayer(sdk34.replace("state:started", "state:$state")).live)
        }
        assertTrue(VoipJudgeSignal.readPlayer(sdk34.replace(" state:started", "")).live)
        assertEquals(87, VoipJudgeSignal.readPlayer(sdk34.replace(" state:started", "")).piid)
    }

    @Test
    fun `I6 the state word is compared without case, so an upper-case OEM word is read like the AOSP one`() {
        assertTrue(VoipJudgeSignal.readPlayer(sdk34.replace("state:started", "state:STARTED")).live)
        assertNull(VoipJudgeSignal.readPlayer(sdk34.replace("state:started", "state:STARTED")).unknownWord)
        for (state in listOf("PAUSED", "Stopped", "IDLE", "Released")) {
            assertFalse(state, VoipJudgeSignal.readPlayer(sdk34.replace("state:started", "state:$state")).live)
        }
    }

    @Test
    fun `I6 an unknown state word fails open, the player counts as live and the word is reported for its one line`() {
        for (word in listOf("ducked", "muted", "unknown", "Playing")) {
            val read = VoipJudgeSignal.readPlayer(sdk34.replace("state:started", "state:$word"))
            assertTrue(word, read.live)
            assertEquals(word.lowercase(), read.unknownWord)
        }
        val sig = VoipJudgeSignal.sigOf(listOf(sdk34.replace("state:started", "state:ducked")), listOf(1 to 7))
        assertEquals(1, sig.players)
        assertTrue("a call whose player shows an unknown word is still a pair", sig.pullWorthy)
        assertEquals(setOf("ducked"), sig.unknownWords)
        assertTrue(VoipJudgeSignal.sigOf(listOf(sdk34), listOf(1 to 7)).unknownWords.isEmpty())
    }

    @Test
    fun `text with no piid is read as unparsed, never as a number, and never throws`() {
        for (text in listOf("", "android.media.AudioPlaybackConfiguration@5d7", "piid:", "piid:x7", "piid:99999999999", "AudioPlaybackConfiguration piid:-3 state:started")) {
            assertNull(text, VoipJudgeSignal.readPlayer(text).piid)
        }
    }

    @Test
    fun `a route change alone never changes the signal, on the SDKs that print the device in the text`() {
        assertEquals(VoipJudgeSignal.sigOf(listOf(sdk31), listOf(7 to 7)), VoipJudgeSignal.sigOf(listOf(sdk31Routed), listOf(7 to 7)))
        assertEquals(VoipJudgeSignal.sigOf(listOf(sdk33), listOf(7 to 7)), VoipJudgeSignal.sigOf(listOf(sdk33.replace("deviceId:0", "deviceId:2")), listOf(7 to 7)))
        assertEquals(VoipJudgeSignal.sigOf(listOf(sdk36), listOf(7 to 7)), VoipJudgeSignal.sigOf(listOf(sdk36.replace("deviceIds:[]", "deviceIds:[2]")), listOf(7 to 7)))
        // The hash of those two texts differs (the probe measured it): the signal must not be keyed on it.
        assertNotEquals(sdk31.hashCode(), sdk31Routed.hashCode())
    }

    @Test
    fun `a different piid is a different signal, the same set in another order is not`() {
        val a = sdk34
        val b = sdk34.replace("piid:87", "piid:95")
        assertNotEquals(VoipJudgeSignal.sigOf(listOf(a), listOf(1 to 7)).value, VoipJudgeSignal.sigOf(listOf(b), listOf(1 to 7)).value)
        assertEquals(VoipJudgeSignal.sigOf(listOf(a, b), listOf(1 to 7)).value, VoipJudgeSignal.sigOf(listOf(b, a), listOf(1 to 7)).value)
        assertNotEquals("a second player is a new signal", VoipJudgeSignal.sigOf(listOf(a), listOf(1 to 7)).value, VoipJudgeSignal.sigOf(listOf(a, b), listOf(1 to 7)).value)
    }

    @Test
    fun `a player that is not started is left out of the signal`() {
        val paused = sdk34.replace("state:started", "state:paused")
        assertEquals(VoipJudgeSignal.sigOf(listOf(sdk34), listOf(1 to 7)).value, VoipJudgeSignal.sigOf(listOf(sdk34, paused.replace("piid:87", "piid:88")), listOf(1 to 7)).value)
        assertEquals(0, VoipJudgeSignal.sigOf(listOf(paused), listOf(1 to 7)).players)
    }

    @Test
    fun `recordings are keyed by session and source, and a session read as 0 still counts the recordings`() {
        val one = VoipJudgeSignal.sigOf(listOf(sdk34), listOf(105 to 7))
        val other = VoipJudgeSignal.sigOf(listOf(sdk34), listOf(106 to 7))
        assertNotEquals("a new session is a new recording", one.value, other.value)
        // A foreign recording may be anonymised to session 0: then two recordings are still told from one, by their count.
        val oneAnon = VoipJudgeSignal.sigOf(listOf(sdk34), listOf(0 to 7))
        val twoAnon = VoipJudgeSignal.sigOf(listOf(sdk34), listOf(0 to 7, 0 to 7))
        assertNotEquals(oneAnon.value, twoAnon.value)
        assertEquals(1, oneAnon.recordings)
        assertEquals(2, twoAnon.recordings)
        assertEquals(VoipJudgeSignal.sigOf(listOf(sdk34), listOf(1 to 7, 2 to 7)).value, VoipJudgeSignal.sigOf(listOf(sdk34), listOf(2 to 7, 1 to 7)).value)
    }

    @Test
    fun `only a signal with a call-voice player and a call-voice recording is worth a pull`() {
        assertTrue(VoipJudgeSignal.sigOf(listOf(sdk34), listOf(1 to 7)).pullWorthy)
        assertFalse(VoipJudgeSignal.sigOf(listOf(sdk34), emptyList()).pullWorthy)
        assertFalse(VoipJudgeSignal.sigOf(emptyList(), listOf(1 to 7)).pullWorthy)
        assertFalse(Sig.EMPTY.pullWorthy)
    }

    @Test
    fun `an unparsed player is counted and marked, so the signal still moves with the count`() {
        val one = VoipJudgeSignal.sigOf(listOf("android.media.AudioPlaybackConfiguration@5d7"), listOf(1 to 7))
        val two = VoipJudgeSignal.sigOf(listOf("android.media.AudioPlaybackConfiguration@5d7", "android.media.AudioPlaybackConfiguration@6e8"), listOf(1 to 7))
        assertEquals(1, one.unparsed)
        assertEquals(2, two.unparsed)
        assertEquals(1, one.players)
        assertNotEquals(one.value, two.value)
        assertTrue(one.pullWorthy)
    }

    @Test
    fun `the token bucket gives a burst of 32 and then one token every 30 seconds`() {
        var bucket = VoipJudgeSignal.Bucket()
        repeat(32) {
            val r = VoipJudgeSignal.reserve(bucket, 1_000_000L)
            assertEquals("burst token $it", 1_000_000L, r.readyAtMs)
            bucket = r.bucket
        }
        val next = VoipJudgeSignal.reserve(bucket, 1_000_000L)
        assertEquals("the 33rd waits for a refill", 1_030_000L, next.readyAtMs)
        val after = VoipJudgeSignal.reserve(next.bucket, 1_000_000L)
        assertEquals("I2: a reservation made while one is outstanding waits at most one token, never behind a debt", 1_030_000L, after.readyAtMs)
    }

    @Test
    fun `the bucket refills with time but never holds more than the burst`() {
        var bucket = VoipJudgeSignal.Bucket()
        repeat(32) { bucket = VoipJudgeSignal.reserve(bucket, 0L).bucket }
        val later = VoipJudgeSignal.reserve(bucket, 90_000L)
        assertEquals("three tokens came back", 90_000L, later.readyAtMs)
        var full = VoipJudgeSignal.Bucket()
        val farLater = 3_600_000L * 10
        repeat(32) { full = VoipJudgeSignal.reserve(full, farLater).bucket }
        assertEquals("an hour of idle gives no more than the burst", farLater + 30_000L, VoipJudgeSignal.reserve(full, farLater).readyAtMs)
    }
}
