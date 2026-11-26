/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.FailureReason
import com.baba.callvault.data.health.UnverifiedReason
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * BabApps #432, the table over the design's rules (section 1b) and every CH03 path that sub-batch A closes. Each row builds the
 * facts the way the service does at the end of a call and asks the one verdict function.
 */
class CallVerdictTest {

    // A window is 100 ms. seg(seconds, peak0, peak1) is that many seconds of one sound level per channel.
    private data class Seg(val seconds: Double, val p0: Int, val p1: Int)

    private fun seg(seconds: Double, p0: Int, p1: Int) = Seg(seconds, p0, p1)
    private val loud = 3_000

    private fun track(channels: Int = 2, vararg segs: Seg): CaptureLevelTrack {
        val b = CaptureLevelTrack.Builder(channels)
        for (s in segs) repeat((s.seconds * 10).toInt()) { b.add(if (channels == 1) intArrayOf(s.p0) else intArrayOf(s.p0, s.p1)) }
        return b.build()
    }

    private fun facts(
        track: CaptureLevelTrack?,
        connection: Connection = Connection.Yes(0L),
        finish: FinishState = FinishState.FINALISED,
        path: CapturePath = CapturePath.DIRECT,
        size: Long = 500_000L,
        mute: List<Span> = emptyList(),
        hold: List<Span> = emptyList(),
        holdUnknown: List<Span> = emptyList(),
        notHeldAt: Long = -1L,
        micBlockedAt: List<Long> = emptyList(),
        readFaultMs: Long = 0L,
        zeroRunSupported: Boolean = true,
        daemonLost: Boolean = false,
        voip: VoipFacts? = null,
        noSound: FailureReason = FailureReason.NO_SOUND,
    ) = CallFacts(
        path = path, finish = finish, sizeBytes = size, daemonLost = daemonLost, track = track, connection = connection,
        muteSpans = mute, holdSpans = hold, holdUnknownSpans = holdUnknown, holdKnownNotHeldAtMs = notHeldAt,
        zeroRunSupported = zeroRunSupported, micBlockedAtMs = micBlockedAt, readFaultMs = readFaultMs, voip = voip, noSoundReason = noSound,
    )

    private fun judge(f: CallFacts) = CallVerdict.judge(f)
    private fun failed(r: FailureReason, detail: String? = null) = CallOutcome.Failed(r, detail)
    private fun unverified(r: UnverifiedReason) = CallOutcome.Unverified(r)

    private val healthy = track(2, seg(30.0, loud, loud))

    // ---- the file itself ----

    @Test
    fun `a clean two-channel call with sound on both sides is verified`() {
        assertEquals(CallOutcome.Verified, judge(facts(healthy)))
    }

    @Test
    fun `a lost recorder outranks the empty file it caused`() {
        assertEquals(failed(FailureReason.DAEMON_DIED), judge(facts(null, daemonLost = true, size = 0L)))
    }

    @Test
    fun `a late finish whose file does not open is a no-audio failure`() {
        assertEquals(failed(FailureReason.NO_AUDIO), judge(facts(healthy, finish = FinishState.FAILED_RAW_KEPT)))
    }

    @Test
    fun `empty and header-only files, and the smallest real one`() {
        assertEquals(failed(FailureReason.EMPTY_FILE), judge(facts(healthy, size = 0L)))
        assertEquals(failed(FailureReason.EMPTY_FILE), judge(facts(healthy, size = -1L)))
        assertEquals(failed(FailureReason.NO_AUDIO), judge(facts(healthy, size = 98L)))
        assertEquals(CallOutcome.Verified, judge(facts(healthy, size = 1_024L)))
    }

    @Test
    fun `path 19, the header stub of a call that never connected is not connected and not a failure`() {
        assertEquals(CallOutcome.NotConnected, judge(facts(null, connection = Connection.No, size = 98L)))
    }

    // ---- path 1 and 2: connected, from the call and not from a setting ----

    @Test
    fun `path 1, an outgoing call the call log says never connected is not connected`() {
        assertEquals(CallOutcome.NotConnected, judge(facts(track(2, seg(30.0, 0, 0)), connection = Connection.No)))
    }

    @Test
    fun `path 1, ringback before the answer is never judged, silence after it is`() {
        // 10 s of ringback tone on the far channel, then 20 s of exact zeros: the answer came at 10 s.
        val t = track(2, seg(10.0, 0, loud), seg(20.0, 0, 0))
        assertEquals(failed(FailureReason.NO_SOUND), judge(facts(t, connection = Connection.Yes(10_000L))))
        // The same capture judged from the dial would have counted the ringback as sound.
        assertEquals(CallOutcome.Verified, judge(facts(track(2, seg(10.0, loud, loud), seg(20.0, 0, 0)), connection = Connection.Yes(0L))))
    }

    @Test
    fun `path 1, an outgoing call with sound after the answer is verified`() {
        val t = track(2, seg(10.0, 0, 0), seg(30.0, loud, loud))
        assertEquals(CallOutcome.Verified, judge(facts(t, connection = Connection.Yes(10_000L))))
    }

    @Test
    fun `an unreadable connection with no sound heard is unverified, with sound it is verified`() {
        assertEquals(unverified(UnverifiedReason.CONNECTION_UNKNOWN), judge(facts(track(2, seg(30.0, 0, 0)), connection = Connection.Unknown)))
        assertEquals(CallOutcome.Verified, judge(facts(healthy, connection = Connection.Unknown)))
    }

    // ---- rule 5: Microphone access ----

    @Test
    fun `path 17, the OP9 call, 38 s with the toggle off from 13 s, names the toggle whatever the threshold`() {
        // tail0=25500 of ms=38442: sound for 12.9 s, then exact zeros on both channels. Mic access read BLOCKED at +13 s.
        val t = track(2, seg(12.9, loud, loud), seg(25.5, 0, 0))
        assertEquals(failed(FailureReason.PART_SILENT_MIC_OFF), judge(facts(t, micBlockedAt = listOf(13_000L), notHeldAt = 30_000L)))
    }

    @Test
    fun `path 17, a three second zero stretch under a blocked toggle is named though far under 30 s`() {
        val t = track(2, seg(20.0, loud, loud), seg(3.0, 0, 0))
        assertEquals(failed(FailureReason.PART_SILENT_MIC_OFF), judge(facts(t, micBlockedAt = listOf(21_000L))))
    }

    @Test
    fun `path 17, own side zero under a blocked toggle while the far side talks is named, not a lost side`() {
        val t = track(2, seg(30.0, 0, loud))
        assertEquals(failed(FailureReason.PART_SILENT_MIC_OFF), judge(facts(t, micBlockedAt = listOf(1_000L))))
    }

    @Test
    fun `path 17, a toggle off the whole call with nothing heard is the no-sound-mic-off failure`() {
        assertEquals(failed(FailureReason.NO_SOUND_MIC_OFF), judge(facts(track(2, seg(30.0, 0, 0)), micBlockedAt = listOf(500L))))
    }

    @Test
    fun `a blocked reading with sound the whole call and no zeros changes nothing`() {
        assertEquals(CallOutcome.Verified, judge(facts(healthy, micBlockedAt = listOf(5_000L))))
    }

    @Test
    fun `a stretch of zeros that ended long before the reading is not blamed on the toggle`() {
        // zeros at 0-3 s, sound after; the toggle was read BLOCKED at 25 s (turned off just then, after the stretch).
        val t = track(2, seg(3.0, 0, 0), seg(27.0, loud, loud))
        assertEquals(CallOutcome.Verified, judge(facts(t, micBlockedAt = listOf(25_000L))))
    }

    // ---- rule 6 ----

    @Test
    fun `every channel silent for a connected call is the cause the evidence names`() {
        assertEquals(failed(FailureReason.NO_SOUND), judge(facts(track(2, seg(30.0, 0, 0)))))
        assertEquals(failed(FailureReason.NO_SOUND_BLUETOOTH), judge(facts(track(2, seg(30.0, 0, 0)), noSound = FailureReason.NO_SOUND_BLUETOOTH)))
        assertEquals(failed(FailureReason.NO_SOUND), judge(facts(track(2, seg(30.0, 50, 100)))))
    }

    @Test
    fun `a call shorter than the judged length is not called silent`() {
        assertEquals(CallOutcome.Verified, judge(facts(track(2, seg(4.0, 0, 0)))))
    }

    // ---- rule 7: Q1, a lost side ----

    @Test
    fun `path 20, one channel exact zero for the whole connected call while the other has sound is a lost side`() {
        assertEquals(failed(FailureReason.SIDE_LOST), judge(facts(track(2, seg(30.0, 0, loud)))))
        assertEquals(failed(FailureReason.SIDE_LOST), judge(facts(track(2, seg(30.0, loud, 0)))))
    }

    @Test
    fun `path 20, it applies to the handoff, the late handoff, the scrcpy and the app-call mixes alike`() {
        for (path in listOf(CapturePath.HANDOFF, CapturePath.HANDOFF_LATE, CapturePath.SCRCPY_DAEMON, CapturePath.SCRCPY_LOCAL, CapturePath.VOIP)) {
            assertEquals(path.name, failed(FailureReason.SIDE_LOST), judge(facts(track(2, seg(30.0, 0, loud)), path = path)))
        }
    }

    @Test
    fun `a mute spanning the whole call excuses the zero side`() {
        assertEquals(CallOutcome.Verified, judge(facts(track(2, seg(30.0, 0, loud)), mute = listOf(Span(0L, 30_000L)))))
    }

    @Test
    fun `a mute covering only half of the call does not excuse it`() {
        assertEquals(failed(FailureReason.SIDE_LOST), judge(facts(track(2, seg(30.0, 0, loud)), mute = listOf(Span(0L, 15_000L)))))
    }

    @Test
    fun `a mute and a hold that together cover the call excuse it`() {
        assertEquals(
            CallOutcome.Verified,
            judge(facts(track(2, seg(30.0, 0, loud)), mute = listOf(Span(0L, 14_000L)), hold = listOf(Span(13_000L, 30_000L)))),
        )
    }

    @Test
    fun `a mono capture can show no sides and is never a lost side`() {
        assertEquals(CallOutcome.Verified, judge(facts(track(1, seg(30.0, loud, 0)))))
    }

    @Test
    fun `dither on a channel is not an exact zero, so not a lost side`() {
        assertEquals(CallOutcome.Verified, judge(facts(track(2, seg(30.0, 40, loud)))))
    }

    @Test
    fun `a side that came back is not a lost side`() {
        assertEquals(CallOutcome.Verified, judge(facts(track(2, seg(10.0, 0, loud), seg(20.0, loud, loud)))))
    }

    @Test
    fun `a call under the judged length is not judged for sides`() {
        assertEquals(CallOutcome.Verified, judge(facts(track(2, seg(4.0, 0, loud)))))
    }

    // ---- rule 8, path 18: capture read faults ----

    @Test
    fun `path 18, thirty seconds of failed reads is part silent with the cause in the detail`() {
        assertEquals(failed(FailureReason.PART_SILENT, "read faults"), judge(facts(healthy, readFaultMs = 30_000L)))
    }

    @Test
    fun `path 18, a fifth of the span in failed reads is part silent, a blip is not`() {
        assertEquals(failed(FailureReason.PART_SILENT, "read faults"), judge(facts(healthy, readFaultMs = 6_000L)))
        assertEquals(CallOutcome.Verified, judge(facts(healthy, readFaultMs = 500L)))
    }

    // ---- rule 9, path 15 and 16: the silent tail, hold and mute ----

    private val lostTail = track(2, seg(60.0, loud, loud), seg(60.0, 0, 0))

    @Test
    fun `a lost capture whose tail was positively checked as not held is part silent`() {
        assertEquals(failed(FailureReason.PART_SILENT), judge(facts(lostTail, notHeldAt = 100_000L)))
    }

    @Test
    fun `path 15, a hold span inside the tail keeps the call verified`() {
        assertEquals(CallOutcome.Verified, judge(facts(lostTail, hold = listOf(Span(61_000L, 120_000L)), notHeldAt = 50_000L)))
    }

    @Test
    fun `path 16, a mute span inside the tail keeps the call verified`() {
        assertEquals(CallOutcome.Verified, judge(facts(lostTail, mute = listOf(Span(70_000L, 90_000L)), notHeldAt = 50_000L)))
    }

    @Test
    fun `a mute long before the tail does not excuse it`() {
        assertEquals(failed(FailureReason.PART_SILENT), judge(facts(lostTail, mute = listOf(Span(5_000L, 6_000L)), notHeldAt = 100_000L)))
    }

    @Test
    fun `a long tail whose hold state is unknown is unverified, never verified`() {
        assertEquals(unverified(UnverifiedReason.HOLD_UNKNOWN), judge(facts(lostTail)))
        assertEquals(unverified(UnverifiedReason.HOLD_UNKNOWN), judge(facts(lostTail, holdUnknown = listOf(Span(100_000L, 100_000L)), notHeldAt = 90_000L)))
        assertEquals(unverified(UnverifiedReason.HOLD_UNKNOWN), judge(facts(lostTail, notHeldAt = 100_000L, zeroRunSupported = false)))
    }

    @Test
    fun `a gap that recovered is no verdict`() {
        assertEquals(CallOutcome.Verified, judge(facts(track(2, seg(60.0, loud, loud), seg(40.0, 0, 0), seg(60.0, loud, loud)))))
    }

    // ---- rule 10, VoIP ----

    @Test
    fun `an app call whose far side was not heard is one-sided and one that was heard is verified`() {
        assertEquals(failed(FailureReason.ONE_SIDED), judge(facts(null, path = CapturePath.VOIP, voip = VoipFacts(farHeard = false))))
        assertEquals(CallOutcome.Verified, judge(facts(null, path = CapturePath.VOIP, voip = VoipFacts(farHeard = true))))
    }

    // ---- rule 11: never Verified without proof ----

    @Test
    fun `path 5 and 6 as far as A reaches, an unfinished or unknown container is never verified`() {
        assertEquals(unverified(UnverifiedReason.FINISH_UNFINALISED), judge(facts(healthy, finish = FinishState.UNFINALISED)))
        assertEquals(unverified(UnverifiedReason.FINISH_UNKNOWN), judge(facts(healthy, finish = FinishState.UNKNOWN)))
    }

    @Test
    fun `path 3, a capture that measured nothing is unverified, not verified`() {
        assertEquals(unverified(UnverifiedReason.NOT_MEASURED), judge(facts(null, path = CapturePath.SCRCPY_DAEMON)))
        assertEquals(unverified(UnverifiedReason.NOT_MEASURED), judge(facts(null, path = CapturePath.SCRCPY_LOCAL)))
    }

    @Test
    fun `a levels line cut at the size cap leaves the cut part not measured, so never verified`() {
        val b = CaptureLevelTrack.Builder(2)
        repeat(300) { b.add(if (it % 2 == 0) intArrayOf(loud, loud) else intArrayOf(loud, 0)) }
        val cut = b.build().cappedTo(400)
        assertEquals(true, cut.truncated)
        assertEquals(unverified(UnverifiedReason.NOT_MEASURED), judge(facts(cut)))
    }

    @Test
    fun `a failure outranks an unfinished container`() {
        assertEquals(failed(FailureReason.SIDE_LOST), judge(facts(track(2, seg(30.0, 0, loud)), finish = FinishState.UNFINALISED)))
    }

    // ---- precedence ----

    @Test
    fun `precedence, recorder lost beats the toggle, the toggle beats a lost side, a lost side beats the silent tail`() {
        val sideLost = track(2, seg(30.0, 0, loud))
        assertEquals(failed(FailureReason.DAEMON_DIED), judge(facts(sideLost, daemonLost = true, micBlockedAt = listOf(0L))))
        assertEquals(failed(FailureReason.PART_SILENT_MIC_OFF), judge(facts(sideLost, micBlockedAt = listOf(0L))))
        assertEquals(failed(FailureReason.SIDE_LOST), judge(facts(sideLost)))
    }

    // ---- the evidence line ----

    @Test
    fun `the evidence line says what the verdict was built from and that a mono capture shows no sides`() {
        val mono = track(1, seg(30.0, loud, 0))
        val line = CallVerdict.evidence(facts(mono, mute = listOf(Span(0L, 1_000L))), CallOutcome.Verified)
        assert("sides=not measurable" in line) { line }
        assert("verdict=VERIFIED" in line) { line }
        assert("muted, by the user or another app" in line) { line }
    }
}
