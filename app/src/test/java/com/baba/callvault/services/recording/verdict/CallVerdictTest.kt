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
        legacyLoudest: Int = -1,
        legacyMillis: Long = 0L,
        nearChannel: Int? = 0,
        micAllowedAt: List<Long> = emptyList(),
        nearSource: String = "app",
    ) = CallFacts(
        path = path, finish = finish, sizeBytes = size, daemonLost = daemonLost, track = track, connection = connection,
        muteSpans = mute, holdSpans = hold, holdUnknownSpans = holdUnknown, holdKnownNotHeldAtMs = notHeldAt,
        zeroRunSupported = zeroRunSupported, micBlockedAtMs = micBlockedAt, readFaultMs = readFaultMs, voip = voip, noSoundReason = noSound,
        legacyLoudest = legacyLoudest, legacyMillis = legacyMillis, nearChannel = nearChannel,
        micAllowedAtMs = micAllowedAt, nearSource = nearSource,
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
    fun `an unreadable connection is unverified whether or not sound was heard`() {
        assertEquals(unverified(UnverifiedReason.CONNECTION_UNKNOWN), judge(facts(track(2, seg(30.0, 0, 0)), connection = Connection.Unknown)))
        assertEquals(unverified(UnverifiedReason.CONNECTION_UNKNOWN), judge(facts(healthy, connection = Connection.Unknown)))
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
        assertEquals(failed(FailureReason.OWN_SIDE_MIC_OFF), judge(facts(t, micBlockedAt = listOf(1_000L))))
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
        assertEquals(failed(FailureReason.OTHER_SIDE_LOST), judge(facts(track(2, seg(30.0, loud, 0)))))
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
    fun `path 16, a 20 s mute inside a 60 s dead tail does not excuse it`() {
        assertEquals(failed(FailureReason.PART_SILENT), judge(facts(lostTail, mute = listOf(Span(70_000L, 90_000L)), notHeldAt = 100_000L)))
    }

    @Test
    fun `path 16, a mute that covers the whole tail excuses it`() {
        assertEquals(CallOutcome.Verified, judge(facts(lostTail, mute = listOf(Span(60_000L, 120_000L)), notHeldAt = 50_000L)))
    }

    @Test
    fun `a hold that covers most of the tail and a mute that covers the rest together excuse it`() {
        assertEquals(
            CallOutcome.Verified,
            judge(facts(lostTail, hold = listOf(Span(60_000L, 95_000L)), mute = listOf(Span(90_000L, 120_000L)), notHeldAt = 50_000L)),
        )
    }

    @Test
    fun `a hold span that only touches the tail does not excuse it`() {
        assertEquals(failed(FailureReason.PART_SILENT), judge(facts(lostTail, hold = listOf(Span(100_000L, 101_000L)), notHeldAt = 119_000L)))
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
        // No record from the app-call capture: heard or not, nothing proves the near side, so never Verified (BabApps #432, round 2).
        assertEquals(unverified(UnverifiedReason.NOT_MEASURED), judge(facts(null, path = CapturePath.VOIP, voip = VoipFacts(farHeard = true))))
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
        assertEquals(unverified(UnverifiedReason.TRUNCATED), judge(facts(cut)))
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
        assertEquals(failed(FailureReason.OWN_SIDE_MIC_OFF), judge(facts(sideLost, micBlockedAt = listOf(0L))))
        assertEquals(failed(FailureReason.SIDE_LOST), judge(facts(sideLost)))
    }

    // ---- the evidence line ----

    @Test
    fun `the evidence line says what the verdict was built from and that a mono capture shows no sides`() {
        val mono = track(1, seg(30.0, loud, 0))
        val line = CallVerdict.evidence(facts(mono, mute = listOf(Span(0L, 1_000L))), CallOutcome.Verified).toString()
        assert("sides=not measurable" in line) { line }
        assert("verdict=VERIFIED" in line) { line }
        assert("muted, by the user or another app" in line) { line }
    }

    // ---- round 2: rules 7, 8 and 9 need a connection that is known ----

    @Test
    fun `an unknown connection with near sound and a zero far side for 30 s is not a lost side`() {
        assertEquals(unverified(UnverifiedReason.CONNECTION_UNKNOWN), judge(facts(track(2, seg(30.0, loud, 0)), connection = Connection.Unknown)))
    }

    @Test
    fun `an unknown connection with ringback on one channel and zeros on the other is not a lost side`() {
        assertEquals(unverified(UnverifiedReason.CONNECTION_UNKNOWN), judge(facts(track(2, seg(30.0, 0, loud)), connection = Connection.Unknown)))
    }

    @Test
    fun `an unknown connection never gets the read-fault or silent-tail failures either`() {
        assertEquals(unverified(UnverifiedReason.CONNECTION_UNKNOWN), judge(facts(healthy, connection = Connection.Unknown, readFaultMs = 30_000L)))
        assertEquals(unverified(UnverifiedReason.CONNECTION_UNKNOWN), judge(facts(lostTail, connection = Connection.Unknown, notHeldAt = 100_000L)))
    }

    @Test
    fun `the toggle still names its cause when the connection is unknown`() {
        assertEquals(failed(FailureReason.OWN_SIDE_MIC_OFF), judge(facts(track(2, seg(30.0, 0, loud)), connection = Connection.Unknown, micBlockedAt = listOf(1_000L))))
    }

    // ---- round 2: a cut record is never judged on its missing part ----

    @Test
    fun `a cut record is unverified as truncated and is not called silent, lost-sided or a dead tail`() {
        val zeros = CaptureLevelTrack.Builder(2).also { bb -> repeat(400) { bb.add(intArrayOf(0, 0)) } }.build().markedTruncated()
        assertEquals(unverified(UnverifiedReason.TRUNCATED), judge(facts(zeros)))
        val oneSide = CaptureLevelTrack.Builder(2).also { bb -> repeat(400) { bb.add(intArrayOf(0, loud)) } }.build().markedTruncated()
        assertEquals(unverified(UnverifiedReason.TRUNCATED), judge(facts(oneSide)))
    }

    // ---- round 2: the older peak line still names a call that was silent end to end ----

    @Test
    fun `no record but a legacy peak that shows silence is still a no-sound call`() {
        assertEquals(failed(FailureReason.NO_SOUND), judge(facts(null, legacyLoudest = 0, legacyMillis = 30_000L)))
        assertEquals(failed(FailureReason.NO_SOUND), judge(facts(null, legacyLoudest = 100, legacyMillis = 30_000L)))
    }

    @Test
    fun `no record and a legacy peak that heard sound, or a call too short to judge, is not measured`() {
        assertEquals(unverified(UnverifiedReason.NOT_MEASURED), judge(facts(null, legacyLoudest = 3_000, legacyMillis = 30_000L)))
        assertEquals(unverified(UnverifiedReason.NOT_MEASURED), judge(facts(null, legacyLoudest = 0, legacyMillis = 3_000L)))
        assertEquals(unverified(UnverifiedReason.NOT_MEASURED), judge(facts(null, legacyLoudest = 0, legacyMillis = 30_000L, connection = Connection.Unknown)))
    }

    // ---- round 2: app calls ----

    @Test
    fun `an app call with Microphone access off and the far side heard is named, on its near side`() {
        val t = track(2, seg(10.0, loud, loud), seg(30.0, 0, loud))
        assertEquals(
            failed(FailureReason.PART_SILENT_MIC_OFF),
            judge(facts(t, path = CapturePath.VOIP, voip = VoipFacts(farHeard = true), micBlockedAt = listOf(40_000L))),
        )
    }

    @Test
    fun `an app call whose near side is zero for the whole call is a lost side of yours, a dead far side is left to the far-side check`() {
        val t = track(2, seg(30.0, 0, loud))
        assertEquals(failed(FailureReason.SIDE_LOST), judge(facts(t, path = CapturePath.VOIP, voip = VoipFacts(farHeard = true))))
        assertEquals(CallOutcome.Verified, judge(facts(t, path = CapturePath.VOIP, voip = VoipFacts(farHeard = true), mute = listOf(Span(0L, 30_000L)))))
        assertEquals(failed(FailureReason.ONE_SIDED), judge(facts(track(2, seg(30.0, loud, 0)), path = CapturePath.VOIP, voip = VoipFacts(farHeard = false))))
    }

    // ---- round 2: the evidence line carries what a report needs ----

    @Test
    fun `the evidence line names the dead channel, the tail, its coverage, the offset source and the mic reads`() {
        val f = facts(track(2, seg(30.0, 0, loud)), mute = listOf(Span(0L, 10_000L))).copy(micReads = 3, offsetSource = "call-log")
        val line = CallVerdict.evidence(f, judge(f)).toString()
        for (key in listOf("dead_ch=0", "zero_from_first_window=true", "tail_ms=0", "tail_covered_ms=", "offset_source=call-log", "mic_reads=3")) {
            assert(key in line) { "$key missing from: $line" }
        }
    }

    @Test
    fun `judging the largest record the cap allows is O(runs) and tiny, fit for the main thread`() {
        val b = CaptureLevelTrack.Builder(2)
        repeat(60_000) { b.add(if (it % 2 == 0) intArrayOf(0, loud) else intArrayOf(loud, 0)) }
        val big = b.build()
        val f = facts(big)
        judge(f) // warm
        val t0 = System.nanoTime()
        repeat(20) { judge(f) }
        val perCallMs = (System.nanoTime() - t0) / 20 / 1_000_000
        println("JUDGE_WORST_CASE_MS=$perCallMs windows=${big.windows}")
        assert(perCallMs < 50) { "judge took $perCallMs ms" }
    }

    // ---- round 3 ----

    @Test
    fun `an app call that lost your side is a lost side, and the call app's mute covering it excuses it`() {
        val t = track(2, seg(30.0, 0, loud))
        val voip = VoipFacts(farHeard = true)
        assertEquals(failed(FailureReason.SIDE_LOST), judge(facts(t, path = CapturePath.VOIP, voip = voip)))
        assertEquals(CallOutcome.Verified, judge(facts(t, path = CapturePath.VOIP, voip = voip, mute = listOf(Span(0L, 30_000L)))))
        assertEquals(failed(FailureReason.SIDE_LOST), judge(facts(t, path = CapturePath.VOIP, voip = voip, mute = listOf(Span(0L, 10_000L)))))
    }

    @Test
    fun `an app call whose far side is dead is said once, as one-sided, not also as a lost side`() {
        assertEquals(
            failed(FailureReason.ONE_SIDED),
            judge(facts(track(2, seg(30.0, loud, 0)), path = CapturePath.VOIP, voip = VoipFacts(farHeard = false))),
        )
    }

    @Test
    fun `the wording follows the dead channel, channel 0 being your side`() {
        assertEquals(failed(FailureReason.SIDE_LOST), judge(facts(track(2, seg(30.0, 0, loud)))))
        assertEquals(failed(FailureReason.OTHER_SIDE_LOST), judge(facts(track(2, seg(30.0, loud, 0)))))
    }

    @Test
    fun `ringback that runs on into a dither-only answered call is no sound, not verified`() {
        // 10 s of ringback sound on the far channel, then 20 s of dither only on both channels: the answer came at 10 s.
        val b = CaptureLevelTrack.Builder(2)
        repeat(100) { b.add(intArrayOf(0, loud)) }
        repeat(200) { b.add(intArrayOf(40, 40)) }
        assertEquals(failed(FailureReason.NO_SOUND), judge(facts(b.build(), connection = Connection.Yes(10_000L))))
    }

    @Test
    fun `sound that begins after the answer offset still counts when the run started before it`() {
        val b = CaptureLevelTrack.Builder(2)
        repeat(100) { b.add(intArrayOf(40, 40)) }
        repeat(200) { b.add(intArrayOf(loud, loud)) }
        assertEquals(CallOutcome.Verified, judge(facts(b.build(), connection = Connection.Yes(10_000L))))
    }

    @Test
    fun `a finished real-size file judged unconnected-unknown or cut is a failure of neither, only unverified`() {
        assertEquals(unverified(UnverifiedReason.CONNECTION_UNKNOWN), judge(facts(healthy, connection = Connection.Unknown)))
    }

    // ---- round 3, checklist v2 Q5: a verdict must not name a side by a method that can be wrong ----

    @Test
    fun `a carrier call whose near channel is not known says only that one side is gone, never whose`() {
        assertEquals(failed(FailureReason.ONE_SIDE_LOST), judge(facts(track(2, seg(30.0, 0, loud)), nearChannel = null)))
        assertEquals(failed(FailureReason.ONE_SIDE_LOST), judge(facts(track(2, seg(30.0, loud, 0)), nearChannel = null)))
    }

    @Test
    fun `with the near channel known the wording follows it, whichever channel it is`() {
        assertEquals(failed(FailureReason.SIDE_LOST), judge(facts(track(2, seg(30.0, loud, 0)), nearChannel = 1)))
        assertEquals(failed(FailureReason.OTHER_SIDE_LOST), judge(facts(track(2, seg(30.0, 0, loud)), nearChannel = 1)))
    }

    @Test
    fun `your side is claimed under the toggle only when the near channel is known and is the dead one`() {
        assertEquals(failed(FailureReason.OWN_SIDE_MIC_OFF), judge(facts(track(2, seg(30.0, loud, 0)), nearChannel = 1, micBlockedAt = listOf(1_000L))))
        // Physical evidence, not a map: the toggle silences only the microphone, so a channel dead for the whole call while blocked is yours.
        assertEquals(failed(FailureReason.OWN_SIDE_MIC_OFF), judge(facts(track(2, seg(30.0, loud, 0)), nearChannel = null, micBlockedAt = listOf(1_000L))))
        assertEquals("the other side is the dead one: it is said as that, not as the toggle", failed(FailureReason.OTHER_SIDE_LOST), judge(facts(track(2, seg(30.0, loud, 0)), nearChannel = 0, micBlockedAt = listOf(1_000L))))
    }

    // ---- round 4 ----

    @Test
    fun `an outgoing call whose ringback runs straight into speech is verified, not no-sound`() {
        // 300 windows of sound on both channels, one non-zero run each, answered at 10 s: the reviewer's call.
        assertEquals(CallOutcome.Verified, judge(facts(track(2, seg(30.0, loud, loud)), connection = Connection.Yes(10_000L))))
    }

    @Test
    fun `ringback then a quiet gap then speech with no zero window is verified`() {
        val b = CaptureLevelTrack.Builder(2)
        repeat(100) { b.add(intArrayOf(0, loud)) }
        repeat(50) { b.add(intArrayOf(40, 40)) }
        repeat(150) { b.add(intArrayOf(loud, loud)) }
        assertEquals(CallOutcome.Verified, judge(facts(b.build(), connection = Connection.Yes(10_000L))))
    }

    @Test
    fun `a blocked reading that a later allowed reading ended does not blame the toggle for a later stretch of zeros`() {
        // Blocked at 1 s, allowed again at 5 s; a 4 s zero stretch at 20 s is a dropout, not the toggle.
        val t = track(2, seg(20.0, loud, loud), seg(4.0, 0, loud), seg(6.0, loud, loud))
        assertEquals(CallOutcome.Verified, judge(facts(t, micBlockedAt = listOf(1_000L), micAllowedAt = listOf(5_000L))))
    }

    @Test
    fun `a stretch of zeros inside the blocked interval is still the toggle`() {
        val t = track(2, seg(2.0, loud, loud), seg(6.0, 0, 0), seg(22.0, loud, loud))
        assertEquals(failed(FailureReason.PART_SILENT_MIC_OFF), judge(facts(t, micBlockedAt = listOf(3_000L), micAllowedAt = listOf(9_000L))))
    }

    // ---- round 5 ----

    @Test
    fun `with the near channel known, zeros on the far channel are never blamed on the toggle`() {
        // Far (channel 1) goes to zeros for 6 s inside a blocked interval; near (channel 0) is loud throughout.
        val t = track(2, seg(10.0, loud, loud), seg(6.0, loud, 0), seg(14.0, loud, loud))
        assertEquals(CallOutcome.Verified, judge(facts(t, nearChannel = 0, micBlockedAt = listOf(11_000L))))
    }

    @Test
    fun `with the near channel known, zeros on the near channel are the toggle`() {
        val t = track(2, seg(10.0, loud, loud), seg(6.0, 0, loud), seg(14.0, loud, loud))
        assertEquals(failed(FailureReason.PART_SILENT_MIC_OFF), judge(facts(t, nearChannel = 0, micBlockedAt = listOf(11_000L))))
    }

    @Test
    fun `with the near channel unknown the current behaviour stays, a zero stretch on any channel`() {
        val t = track(2, seg(10.0, loud, loud), seg(6.0, loud, 0), seg(14.0, loud, loud))
        assertEquals(failed(FailureReason.PART_SILENT_MIC_OFF), judge(facts(t, nearChannel = null, micBlockedAt = listOf(11_000L))))
    }

    @Test
    fun `the stretch that triggered the allowed reading is not blamed on the earlier blocked one`() {
        // Blocked at 1 s; the toggle was switched back on; a dropout began at 6 s and its 2 s run triggered the allowed read at 8 s.
        val t = track(2, seg(6.0, loud, loud), seg(8.0, 0, loud), seg(16.0, loud, loud))
        assertEquals(CallOutcome.Verified, judge(facts(t, micBlockedAt = listOf(1_000L), micAllowedAt = listOf(8_000L))))
    }

    @Test
    fun `the verdict line says where the near channel came from`() {
        val f = facts(track(2, seg(30.0, loud, loud))).copy(nearSource = "learned")
        assert(CallVerdict.evidence(f, judge(f)).toString().contains("near_src=learned"))
    }

    // ---- round 6: "certain" is not "learned" ----

    @Test
    fun `a wrong learned map with the toggle off for part of the call is not verified`() {
        // The map says channel 1 is you (wrong: you are channel 0). Channel 0 is silenced by the toggle for 6 s.
        val t = track(2, seg(10.0, loud, loud), seg(6.0, 0, loud), seg(14.0, loud, loud))
        assertEquals(failed(FailureReason.PART_SILENT_MIC_OFF), judge(facts(t, nearChannel = 1, nearSource = "learned", micBlockedAt = listOf(11_000L))))
    }

    @Test
    fun `a wrong learned map with the toggle off for the whole call never says only your side was recorded`() {
        val t = track(2, seg(30.0, 0, loud))
        val withToggle = judge(facts(t, nearChannel = 1, nearSource = "learned", micBlockedAt = listOf(1_000L)))
        assertEquals("the toggle plus a whole-call dead channel is the physical evidence that channel is yours", failed(FailureReason.OWN_SIDE_MIC_OFF), withToggle)
        val without = judge(facts(t, nearChannel = 1, nearSource = "learned"))
        assertEquals("a learned map never picks the wording", failed(FailureReason.ONE_SIDE_LOST), without)
    }

    @Test
    fun `a learned, override or unknown near channel always gets the neutral wording`() {
        for (src in listOf("learned", "override", "unknown")) {
            assertEquals(src, failed(FailureReason.ONE_SIDE_LOST), judge(facts(track(2, seg(30.0, 0, loud)), nearChannel = 0, nearSource = src)))
            assertEquals(src, failed(FailureReason.ONE_SIDE_LOST), judge(facts(track(2, seg(30.0, loud, 0)), nearChannel = 0, nearSource = src)))
        }
    }

    @Test
    fun `an app call with a certain near channel keeps near-only judging and the named wording`() {
        val t = track(2, seg(10.0, loud, loud), seg(6.0, loud, 0), seg(14.0, loud, loud))
        assertEquals(CallOutcome.Verified, judge(facts(t, nearChannel = 0, nearSource = "app", micBlockedAt = listOf(11_000L))))
        assertEquals(failed(FailureReason.SIDE_LOST), judge(facts(track(2, seg(30.0, 0, loud)), nearChannel = 0, nearSource = "app")))
    }

    // ---- BabApps #500: a LATE app-call start must PROVE its far side; an unmeasured far side is not "heard" ----

    private val lateVoip = VoipFacts(farHeard = true, lateStart = true, farMeasured = false)

    @Test
    fun `a late app-call start whose far side was never measured and not seen in the record is one-sided`() {
        val nearOnly = track(2, seg(30.0, loud, 0))
        assertEquals(failed(FailureReason.ONE_SIDED), judge(facts(nearOnly, path = CapturePath.VOIP, voip = lateVoip.copy(farHeard = true))))
    }

    @Test
    fun `a late start with no level record and no far measurement is one-sided, not unverified`() {
        assertEquals(failed(FailureReason.ONE_SIDED), judge(facts(null, path = CapturePath.VOIP, voip = lateVoip)))
    }

    @Test
    fun `a late start is proven by the recorder's own far-side answer`() {
        val v = VoipFacts(farHeard = true, lateStart = true, farMeasured = true)
        assertEquals(CallOutcome.Verified, judge(facts(healthy, path = CapturePath.VOIP, voip = v)))
    }

    @Test
    fun `a late start is proven by sound on the far channel of the level record`() {
        assertEquals(CallOutcome.Verified, judge(facts(healthy, path = CapturePath.VOIP, voip = lateVoip)))
    }

    @Test
    fun `a late start the recorder measured as not heard is still one-sided`() {
        val v = VoipFacts(farHeard = false, lateStart = true, farMeasured = true)
        assertEquals(failed(FailureReason.ONE_SIDED), judge(facts(healthy, path = CapturePath.VOIP, voip = v)))
    }

    @Test
    fun `a start that was not late keeps today's rule, an unmeasured far side is assumed heard`() {
        val v = VoipFacts(farHeard = true, lateStart = false, farMeasured = false)
        assertEquals(CallOutcome.Verified, judge(facts(healthy, path = CapturePath.VOIP, voip = v)))
    }

    @Test
    fun `a late start whose own side is gone is still named as the lost side first`() {
        val ownGone = track(2, seg(30.0, 0, loud))
        assertEquals(failed(FailureReason.SIDE_LOST), judge(facts(ownGone, path = CapturePath.VOIP, voip = lateVoip)))
    }

    @Test
    fun `a late start's facts are built from the call by AppCallVerdict`() {
        val e = AppCallEvidence(null, connection = Connection.Yes(0L), finish = FinishState.FINALISED)
        val late = AppCallVerdict.facts(400_000L, false, true, e, lateStart = true, farMeasured = false)
        assertEquals(VoipFacts(farHeard = true, lateStart = true, farMeasured = false), late.voip)
        assertEquals(VoipFacts(farHeard = true), AppCallVerdict.facts(400_000L, false, true, e).voip)
    }
}
