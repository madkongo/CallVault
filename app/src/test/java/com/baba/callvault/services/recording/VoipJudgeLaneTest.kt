/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.VoipJudgeRead
import io.mockk.every
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipJudgeLaneTest : VoipJudgeRigBase() {
    @Test fun earlyDebit() {
        host(live = { lineRecordingOnly })
        startDetector()
        pair()
        run(2500)
        val initial = VoipJudgeHistory.state.bucket
        assertEquals(120000L, initial.creditMs)
        run(1500)
        val paid = VoipJudgeHistory.state.bucket
        assertEquals(initial.creditAt(paid.atMs) - 30000, paid.creditMs)
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        run(2000)
        assertEquals(paid, VoipJudgeHistory.state.bucket)
    }

    @Test fun churnAndRestarts() {
        host(live = { lineRecordingOnly })
        repeat(6) { life ->
            VoipJudgeHistory.forgetForTest()
            startDetector()
            assertEquals(120000L, VoipJudgeHistory.state.bucket.creditMs)
            val before = liveCalls.get()
            repeat(240) {
                pair(it + 1)
                run(2250)
                players()
                run(250)
            }
            assertTrue("life $life: ${liveCalls.get() - before}", liveCalls.get() - before in 119..121)
            detector!!.destroy()
            recordings()
        }
        assertTrue(liveCalls.get() <= 720 + 6)
        assertEquals(0, dumpCalls.get())
    }

    @Test fun c1Window() {
        host(live = { lineRecordingOnly })
        startDetector()
        pair()
        run(60000)
        val first = VoipJudgeHistory.state.lastFStartAtMs
        assertNotNull(first)
        val before = liveCalls.get()
        players()
        run(9000)
        players(1)
        run(3000)
        assertEquals(before, liveCalls.get())
        assertEquals(first, VoipJudgeHistory.state.lastFStartAtMs)
        players()
        run(11000)
        val reformed = now()
        players(1)
        run(2500)
        assertEquals(2, VoipJudgeHistory.state.hour.new)
        assertEquals(reformed + VoipNormalModePolicy.HOLD_MS, VoipJudgeHistory.state.lastFStartAtMs)
        assertEquals(before + 1, liveCalls.get())
    }

    @Test fun hostBackAfterDeath() {
        host(live = { throw android.os.DeadObjectException() })
        startDetector()
        pair()
        run(20_000)
        assertFalse(detected())
        host(live = { lineLive })
        VoipJudgePull.hostConnected()
        expectStart(1000)
    }

    @Test fun respawnHour() {
        host(live = { throw android.os.DeadObjectException() })
        startDetector()
        pair()
        repeat(1800) {
            run(2000, 500)
            VoipJudgePull.hostConnected()
        }
        assertTrue("attempts ${liveCalls.get()}", liveCalls.get() in 15..34)
        assertTrue(log().lines().count { "pulled forward (host_back)" in it } <= 16)
        assertEquals(32 * 30000L, VoipJudgeHistory.state.bucket.creditAt(now()))
    }

    @Test fun exemptUnstarted() {
        var answer = lineRecordingOnly
        host(live = { answer })
        startDetector()
        VoipJudgeHistory.state = VoipJudgeHistory.state.copy(dayStartMs = now(), dayLines = 200)
        pair()
        run(25000)
        assertTrue(log(), log().contains("not started yet after 20 s"))
        answer = lineLive
        players(1, 2)
        expectStart(3500)
        assertTrue(log().contains("earlier normal-mode check lines"))
    }

    @Test fun twoOtherBinders() {
        startDetector()
        repeat(2) {
            held.set(true)
            val entered = java.util.concurrent.CountDownLatch(1)
            val hang = dumpHangs()
            host(live = { oldRecorderLive }, dump = { entered.countDown(); hang() })
            pair(it + 1)
            run(6000, 250)
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            players()
            run(250)
        }
        host(live = { lineLive })
        pair(3)
        run(2000)
        val deadline = System.nanoTime() + 3_000_000_000L
        while (detector!!.currentReadRunning && System.nanoTime() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.onSpinWait()
        }
        expectStart(1000)
        assertEquals(2, dumpCalls.get())
    }

    @Test fun playerReturns() {
        var live = lineRecordingOnly
        host(live = { live })
        startDetector()
        pair()
        run(2400, 100)
        players()
        run(200, 100)
        live = lineLive
        players(1)
        expectStart(1900)
    }
    @Test fun newSigEveryTwoAndAHalfSeconds() {
        host(live = { lineRecordingOnly })
        startDetector()
        repeat(1440) {
            pair(it + 1)
            run(2250)
            players()
            run(250)
        }
        assertEquals(720, liveCalls.get())
        assertEquals(0, dumpCalls.get())
    }

    @Test fun unparsedFlapsAreNew() {
        modern({ "$otherLive;aepoch=a:0" })
        startDetector()
        recordings(1)
        repeat(1125) {
            players(-1) // No digits immediately after piid:
            run(2400, 200)
            assertTrue(VoipJudgeHistory.state.sig.unparsed > 0)
            players()
            run(800, 200)
        }
        // At this duty cycle every other HOLD is outside the five-second F gap.
        assertEquals(563, liveCalls.get())
        assertTrue(VoipJudgeHistory.state.memo.isEmpty())
        assertEquals(0, dumpCalls.get())
    }

    @Test fun sameEpochMemo() {
        var owner = lineDump.replace(lineUid.toString(), otherUid.toString()).replace(lineApp, otherApp)
        modern({ "$oldRecorderLive;rec=unread;aepoch=a:0" }, { "$owner;aepoch=a:0" })
        startDetector()
        pair()
        run(3000)
        players()
        run(12000)
        pair()
        run(3000)
        assertEquals(1, dumpCalls.get())
        players()
        run(12000)
        AppPreferences(context).setVoipUserCallApps(setOf(otherApp))
        pair()
        expectStart(3500)
        assertEquals(2, dumpCalls.get())
    }
}
