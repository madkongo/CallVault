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
    @Test fun startupNeedsNoDebit() {
        host(live = { lineRecordingOnly })
        startDetector()
        pair()
        run(2500)
        val initial = VoipJudgeHistory.state.bucket
        assertEquals(120000L, initial.creditMs)
        run(1500)
        val paid = VoipJudgeHistory.state.bucket
        assertEquals(initial, paid)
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
            assertTrue("life $life: ${liveCalls.get() - before}", liveCalls.get() - before == 240)
            detector!!.destroy()
            recordings()
        }
        assertTrue(liveCalls.get() == 1440)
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
        assertEquals(before + 1, liveCalls.get())
        assertNotEquals(first, VoipJudgeHistory.state.lastFStartAtMs)
        players()
        run(11000)
        val reformed = now()
        players(1)
        run(2500)
        assertEquals(3, VoipJudgeHistory.state.hour.new)
        assertEquals(reformed + VoipNormalModePolicy.HOLD_MS, VoipJudgeHistory.state.lastFStartAtMs)
        assertEquals(before + 2, liveCalls.get())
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
        // D16 ready callbacks have their own 10, 20, 40, 80, 160, 300... second backoff.
        // The unchanged dead binder still owes five startup and fifteen ordinary attempts.
        val hostPulls = VoipJudgeHistory.state.hour.host
        assertEquals("host pulls among ${liveCalls.get()} live calls", 16, hostPulls)
        assertEquals(liveCalls.get(), VoipJudgeHistory.state.dispatches.size)
        assertEquals(20, liveCalls.get() - hostPulls)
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
        run(1750)
        assertFalse(detected())
        expectStart(500)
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
        assertEquals(1440, liveCalls.get())
        assertEquals(0, dumpCalls.get())
    }

    @Test fun unparsedFlapsAreNew() {
        host(live = { lineRecordingOnly })
        startDetector()
        recordings(1)
        val origin = now()
        repeat(1125) {
            players(-1)
            run(2400, 200)
            assertTrue(VoipJudgeHistory.state.sig.unparsed > 0)
            if (it < 1124) players()
            run(800, 200)
        }
        assertEquals(1125, liveCalls.get())
        val lines = log().lines().filter { "judge overrun" in it }.map { it.substringAfter("judge overrun").trim() }
        assertEquals((721..1125).map { "$it confirmed formation" }, lines)
        val wait = origin + 4898000L - now()
        run(wait - 1, wait - 1)
        assertEquals(1125, liveCalls.get())
        run(1, 1)
        assertEquals(1126, liveCalls.get())
        assertTrue(VoipJudgeHistory.state.memo.isEmpty())
        assertEquals(0, dumpCalls.get())
    }

    @Test fun overrunSurvivesRecreation() {
        host(live = { lineRecordingOnly })
        startDetector()
        val offset = now()
        VoipJudgeHistory.state = VoipJudgeHistory.state.copy(
            dispatches = List(720) { offset - (720L - it) * 2000 }, dayStartMs = offset, dayLines = 200)
        pair()
        run(4000)
        assertEquals(1, liveCalls.get())
        detector!!.destroy()
        startDetector()
        run(4000)
        assertEquals(1, liveCalls.get())
        players()
        run(500)
        players(1)
        run(4000)
        assertEquals(2, liveCalls.get())
        assertEquals(722, VoipJudgeHistory.state.dispatches.size)
        assertTrue(log().contains("judge overrun 722 confirmed formation"))
    }

    @Test fun sameEpochStillNeedsFreshOwners() {
        var owner = lineDump.replace(lineUid.toString(), otherUid.toString()).replace(lineApp, otherApp)
        modern({ "$oldRecorderLive;rec=unread;aepoch=a:0" }, { "$owner;aepoch=a:0" })
        startDetector()
        pair()
        run(3000)
        players()
        run(12000)
        pair()
        run(3000)
        assertEquals(2, dumpCalls.get())
        players()
        run(12000)
        AppPreferences(context).setVoipUserCallApps(setOf(otherApp))
        pair()
        expectStart(3500)
        assertEquals(3, dumpCalls.get())
    }
}
