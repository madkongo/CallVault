/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.FailureReason
import com.baba.callvault.data.health.UnverifiedReason
import com.baba.callvault.server.CaptureLevelMeter
import com.baba.callvault.server.CaptureLevels
import com.baba.callvault.services.recording.verdict.CapturePath
import com.baba.callvault.services.recording.verdict.Connection
import com.baba.callvault.services.recording.verdict.FinishState
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * BabApps #432 through the real chain the service runs at call end: the level meter measures the PCM, the sampler watches the
 * call once a second (with the real hold parser), the service folds both into the [MixResult] snapshot, and the one verdict
 * judges it. No hand-built facts: a guard that is dead on this path would show here.
 */
class MixResultVerdictWiringTest {

    private val start = 1_000_000L
    private val rate = 8_000

    private fun stereo(seconds: Double, a: Int, b: Int): ByteArray {
        val frames = (seconds * rate).toInt()
        val out = ByteArray(frames * 4)
        for (f in 0 until frames) {
            out[f * 4] = (a and 0xFF).toByte(); out[f * 4 + 1] = (a shr 8).toByte()
            out[f * 4 + 2] = (b and 0xFF).toByte(); out[f * 4 + 3] = (b shr 8).toByte()
        }
        return out
    }

    private class Call(val meter: CaptureLevelMeter, val sampler: CallGuardSampler, val clock: LongArray)

    /** One call: [script] gives, per second, the PCM of that second and what the phone says at that moment. */
    private fun runCall(
        seconds: Int,
        pcm: (Int) -> Pair<Int, Int>,
        muted: (Int) -> Boolean = { false },
        callState: (Int) -> String? = { null },
        micBlockedFrom: Int = Int.MAX_VALUE,
    ): MixResult {
        val clock = longArrayOf(start)
        var second = 0
        var allRun = 0L
        var anyRun = 0L
        var heard = false
        val meter = CaptureLevelMeter(2, rate)
        val sampler = CallGuardSampler(
            readZeroRunMs = { allRun },
            isMuted = { muted(second) },
            readHold = { CallHoldProbe.heldFrom(callState(second)) },
            nowMs = { clock[0] },
            readAnyZeroRunMs = { anyRun },
            readMicBlocked = { second >= micBlockedFrom },
        )
        for (s in 0 until seconds) {
            second = s
            val (a, b) = pcm(s)
            meter.accept(stereo(1.0, a, b), rate * 4)
            if (a > 100 || b > 100) heard = true
            allRun = if (a <= 0 && b <= 0 && heard) allRun + 1_000 else 0
            anyRun = if ((a <= 0 || b <= 0) && heard) anyRun + 1_000 else 0
            sampler.tick()
            clock[0] += 1_000L
        }
        return MixResult(
            appCallMix = false, farHeard = null, levels = meter.levels(), uptimeAtStartMs = start, guard = sampler.seen,
            path = CapturePath.DIRECT, finish = FinishState.FINALISED, connection = Connection.Yes(0L),
        )
    }

    private fun held(fg: Int, bg: Int) = "  mRingingCallState=0\n  mForegroundCallState=$fg\n  mBackgroundCallState=$bg\n"
    private val loud = 3_000

    @Test
    fun `path 17, the OP9 call with Microphone access switched off after 13 s is named, though a 25 s tail is under no threshold of 30 s`() {
        val m = runCall(38, pcm = { if (it < 13) loud to loud else 0 to 0 }, micBlockedFrom = 13)
        assertEquals(CallOutcome.Failed(FailureReason.PART_SILENT_MIC_OFF), m.verdict(sizeBytes = 400_000L))
    }

    @Test
    fun `a 25 s silent tail with the toggle on is under the 30 s tail threshold, as before`() {
        val m = runCall(38, pcm = { if (it < 13) loud to loud else 0 to 0 })
        assertEquals(CallOutcome.Verified, m.verdict(400_000L)) // 25 s is under the 30 s tail threshold: no toggle, no verdict
    }

    @Test
    fun `path 15, the OP9 hold, foreground 0 and background 2 for the rest of the call, is not part silent`() {
        val m = runCall(
            100,
            pcm = { if (it < 40) loud to loud else 0 to 0 },
            callState = { if (it < 40) held(1, 0) else held(0, 2) },
        )
        assertEquals(CallOutcome.Verified, m.verdict(900_000L))
    }

    @Test
    fun `path 15, the same silent tail with the call plainly not held is a lost capture`() {
        val m = runCall(100, pcm = { if (it < 40) loud to loud else 0 to 0 }, callState = { held(1, 0) })
        assertEquals(CallOutcome.Failed(FailureReason.PART_SILENT), m.verdict(900_000L))
    }

    @Test
    fun `path 15, a silent tail whose call state cannot be read is unverified`() {
        val m = runCall(100, pcm = { if (it < 40) loud to loud else 0 to 0 }, callState = { null })
        assertEquals(CallOutcome.Unverified(UnverifiedReason.HOLD_UNKNOWN), m.verdict(900_000L))
    }

    @Test
    fun `path 16, a mute for the whole of a 30 s call excuses the silent own side`() {
        val m = runCall(30, pcm = { 0 to loud }, muted = { true })
        assertEquals(CallOutcome.Verified, m.verdict(300_000L))
    }

    @Test
    fun `path 16, a mute for only the first half does not`() {
        val m = runCall(30, pcm = { 0 to loud }, muted = { it < 12 })
        assertEquals(CallOutcome.Failed(FailureReason.ONE_SIDE_LOST), m.verdict(300_000L))
    }

    @Test
    fun `path 20, a side that is zero all call with no mute is a lost side, and a carrier call does not say whose`() {
        val m = runCall(30, pcm = { 0 to loud })
        assertEquals(CallOutcome.Failed(FailureReason.ONE_SIDE_LOST), m.verdict(300_000L))
        assertEquals(CallOutcome.Failed(FailureReason.SIDE_LOST), m.copy(nearChannel = 0, nearSource = "app").verdict(300_000L))
    }

    @Test
    fun `the record crosses the recorder binder as lines and judges the same afterwards`() {
        val levels = runCall(30, pcm = { 0 to loud }).levels!!
        val onTheWire = levels.line() + "\n" + levels.track!!.line()
        val back = CaptureLevels.parse(onTheWire)
        val m = MixResult(false, null, levels = back, uptimeAtStartMs = start, path = CapturePath.DIRECT, finish = FinishState.FINALISED, connection = Connection.Yes(0L))
        assertEquals(CallOutcome.Failed(FailureReason.ONE_SIDE_LOST), m.verdict(300_000L))
    }

    @Test
    fun `an older recorder sends no record, so the call is unverified and never silently verified`() {
        val m = MixResult(false, null, levels = null, path = CapturePath.DIRECT, finish = FinishState.FINALISED, connection = Connection.Yes(0L))
        assertEquals(CallOutcome.Unverified(UnverifiedReason.NOT_MEASURED), m.verdict(300_000L))
    }

    @Test
    fun `a recorder that did not say its file was finished never earns verified`() {
        val m = runCall(30, pcm = { loud to loud }).copy(finish = FinishState.UNKNOWN)
        assertEquals(CallOutcome.Unverified(UnverifiedReason.FINISH_UNKNOWN), m.verdict(300_000L))
    }

    @Test
    fun `path 22, a recorder that was replaced during the call is a lost recorder, from the snapshot`() {
        val m = runCall(30, pcm = { loud to loud }).copy(daemonLoss = true)
        assertEquals(CallOutcome.Failed(FailureReason.DAEMON_DIED), m.verdict(300_000L))
    }

    @Test
    fun `path 18, the longest run of failed reads rides the snapshot into the verdict`() {
        val m = runCall(30, pcm = { loud to loud }).copy(readFaultMs = 31_000L)
        assertEquals(CallOutcome.Failed(FailureReason.PART_SILENT, "read faults"), m.verdict(300_000L))
    }

    @Test
    fun `the cause a fully silent call names comes from the snapshot's route and other recorders`() {
        val silent = runCall(30, pcm = { 0 to 0 }).copy(route = CallAudioRoute.BLUETOOTH)
        assertEquals(CallOutcome.Failed(FailureReason.NO_SOUND_BLUETOOTH), silent.verdict(300_000L))
        assertEquals(CallOutcome.Failed(FailureReason.NO_SOUND_OTHER_APP), silent.copy(otherRecorders = listOf("a.b")).verdict(300_000L))
    }

    @Test
    fun `a recorder lost mid-call is read from the snapshot, not the live field`() {
        val m = runCall(30, pcm = { loud to loud }).copy(daemonLoss = true)
        assertEquals(CallOutcome.Failed(FailureReason.DAEMON_DIED), m.verdict(300_000L, liveDaemonLoss = false))
    }

    // ---- round 3: the release-time Microphone-access read ----

    @Test
    fun `a call that ends in a zero stretch with no reading wants one read at release`() {
        val ends = runCall(30, pcm = { if (it < 20) loud to loud else 0 to loud }).let { it.copy(guard = it.guard.copy(lastMicReadAtMs = -1L, micReads = 0)) }
        assertEquals(true, ends.endMicReadWanted())
    }

    @Test
    fun `no read at release when the call ended with sound, was already read BLOCKED, or has no record`() {
        assertEquals(false, runCall(30, pcm = { loud to loud }).endMicReadWanted())
        val blocked = runCall(30, pcm = { if (it < 20) loud to loud else 0 to loud }, micBlockedFrom = 21)
        assertEquals(false, blocked.endMicReadWanted())
        assertEquals(false, MixResult(false, null, levels = null).endMicReadWanted())
    }

    @Test
    fun `a reading taken at release is added to the snapshot with its time and counted`() {
        val m = runCall(30, pcm = { if (it < 20) loud to loud else 0 to loud })
        val after = m.withEndMicReading(blocked = true, takenAtMs = start + 29_000L)
        assertEquals(listOf(29_000L), after.guard.micBlockedAtMs.takeLast(1).map { it - start })
        assertEquals(m.guard.micReads + 1, after.guard.micReads)
        assertEquals(CallOutcome.Failed(FailureReason.PART_SILENT_MIC_OFF), after.verdict(400_000L))
    }

    // ---- round 4 ----

    @Test
    fun `the release reading is stamped at the capture end, so a read that returns late still names the toggle`() {
        val m = runCall(30, pcm = { if (it < 20) loud to loud else 0 to loud })
        val endStamp = m.captureEndElapsedMs()
        assertEquals(m.uptimeAtStartMs + 30_000L, endStamp)
        // The read came back 12 s after the call ended: stamped by its own return it would sit past the stretch; stamped at the end it does not.
        val late = m.withEndMicReading(blocked = true, takenAtMs = endStamp)
        assertEquals(CallOutcome.Failed(FailureReason.PART_SILENT_MIC_OFF), late.verdict(400_000L))
    }

    @Test
    fun `a zero tail already read during the call is not read again at release`() {
        // The sampler read Microphone access two seconds into the stretch (allowed): the end read would be a second dumpsy for the same tail.
        val m = runCall(30, pcm = { if (it < 20) loud to loud else 0 to loud })
        assertEquals(true, m.guard.lastMicReadAtMs > m.uptimeAtStartMs + 20_000L)
        assertEquals(false, m.endMicReadWanted())
    }

    @Test
    fun `a zero tail nobody read yet wants the one release read`() {
        val m = runCall(30, pcm = { if (it < 20) loud to loud else 0 to loud }).let { it.copy(guard = it.guard.copy(lastMicReadAtMs = -1L, micReads = 0)) }
        assertEquals(true, m.endMicReadWanted())
    }

    // ---- round 5: a reading is stamped when it was TAKEN, and one that came back long after the call is no reading ----

    @Test
    fun `a reading taken within 3 s of the capture end is stamped at its own time`() {
        val m = runCall(30, pcm = { if (it < 20) loud to loud else 0 to loud }).let { it.copy(guard = it.guard.copy(lastMicReadAtMs = -1L, micReads = 0)) }
        val taken = m.captureEndElapsedMs() + 2_000L
        val after = m.withEndMicReading(blocked = true, takenAtMs = taken)
        assertEquals(listOf(taken), after.guard.micBlockedAtMs)
    }

    @Test
    fun `a reading that came back more than 3 s after the capture end is no reading at all`() {
        val m = runCall(30, pcm = { if (it < 20) loud to loud else 0 to loud }).let { it.copy(guard = it.guard.copy(lastMicReadAtMs = -1L, micReads = 0)) }
        val after = m.withEndMicReading(blocked = true, takenAtMs = m.captureEndElapsedMs() + 5_000L)
        assertEquals(m.guard, after.guard)
        assertEquals(false, after.micBlocked)
    }

    @Test
    fun `a tile switched off just after hang-up plus the far side's post-hang-up zeros is no false failure`() {
        // Far (channel 1) ends in zeros when playback stops; the privacy tile is switched off after the call; the read returns 6 s late.
        val m = runCall(30, pcm = { if (it < 25) loud to loud else loud to 0 }).let { it.copy(guard = it.guard.copy(lastMicReadAtMs = -1L, micReads = 0), nearChannel = 0) }
        val after = m.withEndMicReading(blocked = true, takenAtMs = m.captureEndElapsedMs() + 6_000L)
        assertEquals(CallOutcome.Verified, after.verdict(400_000L))
    }

    @Test
    fun `mic off during the call with the sampler reading BLOCKED still names the cause`() {
        val m = runCall(38, pcm = { if (it < 13) loud to loud else 0 to 0 }, micBlockedFrom = 13)
        assertEquals(CallOutcome.Failed(FailureReason.PART_SILENT_MIC_OFF), m.verdict(400_000L))
    }

    // ---- round 6: the carrier read is launched at stop ----

    @Test
    fun `at stop a zero tail with no reading wants the read, and a late handoff with no levels reads anyway`() {
        val tail = runCall(30, pcm = { if (it < 20) loud to loud else 0 to loud }).let { it.copy(guard = it.guard.copy(lastMicReadAtMs = -1L, micReads = 0)) }
        assertEquals(true, tail.endMicReadWantedAtStop(lateHandoff = false))
        val noLevels = MixResult(false, null, levels = null)
        assertEquals("a late handoff has no levels at stop: one extra shell read", true, noLevels.endMicReadWantedAtStop(lateHandoff = true))
        assertEquals("an older path with no levels and no late handoff has nothing to read for", false, noLevels.endMicReadWantedAtStop(lateHandoff = false))
        assertEquals(false, runCall(30, pcm = { loud to loud }).endMicReadWantedAtStop(lateHandoff = false))
    }
}
