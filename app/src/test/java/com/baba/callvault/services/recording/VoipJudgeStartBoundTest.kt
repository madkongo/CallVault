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
class VoipJudgeStartBoundTest : VoipJudgeRigBase() {
    private fun emptyBucket() {
        VoipJudgeHistory.state = VoipJudgeHistory.state.copy(bucket = VoipJudgeSignal.Bucket(0, now()))
    }

    @Test fun firstGap() {
        var live = otherLive
        host(live = { live })
        startDetector()
        pair()
        run(2500)
        players()
        run(500)
        live = lineLive
        pair(2)
        run(1750)
        assertFalse(detected())
        expectStart(1000)
    }

    @Test fun failedFirstRetriesWithoutCredit() {
        host(live = { oldRecorderLive }, dump = { if (dumpCalls.get() == 1) null else lineDump })
        startDetector()
        emptyBucket()
        pair()
        run(3000)
        assertEquals(1, dumpCalls.get())
        expectStart(1500)
        assertEquals(2, dumpCalls.get())
    }

    @Test fun joinedPairBypassesFloor() {
        var answer: String? = null
        host(live = { oldRecorderLive }, dump = { answer })
        startDetector()
        pair()
        run(2_600_000, 1000)
        assertTrue(dumpCalls.get() >= 12)
        emptyBucket()
        answer = lineDump
        players(1, 2); recordings(1, 2)
        expectStart(3500)
    }

    @Test fun marksReopenSettled() {
        modern({ "$otherLive;aepoch=abc:0" })
        startDetector()
        pair()
        run(8000)
        assertEquals(1, VoipJudgeHistory.state.memo.size)
        emptyBucket()
        AppPreferences(context).setVoipUserCallApps(setOf(otherApp))
        expectStart(1000)
        assertTrue(VoipJudgeHistory.state.memo.isEmpty())
    }

    private fun collision(gap: Long) {
        var answer = "$otherLive;aepoch=abc:0"
        modern({ answer })
        AppPreferences(context).setVoipUserCallApps(setOf(lineApp))
        startDetector()
        pair()
        run(3000)
        assertEquals(1, VoipJudgeHistory.state.memo.size)
        players()
        run(gap)
        answer = "$lineLive;aepoch=abc:1"
        pair()
        expectStart(7500)
        assertTrue(log(), log().contains("audioserver epoch"))
    }

    @Test fun memoEpochCollision() = collision(12_000)
    @Test fun parkedEpochCollision() = collision(9000)

    @Test fun parkedAnswer() {
        host(live = { oldRecorderLive }, dump = dumpTakes(3000) { lineDump })
        startDetector()
        pair()
        run(3000)
        players()
        run(2200)
        assertFalse(detected())
        players(1)
        run(1750)
        assertFalse(detected())
        expectStart(4000)
        assertEquals(2, dumpCalls.get())
    }

    @Test fun flapDuringDump() {
        host(live = { oldRecorderLive }, dump = dumpTakes(3000) { lineDump })
        startDetector()
        pair()
        run(3000)
        players()
        run(200, 100)
        players(1)
        expectStart(5600)
        assertEquals(2, dumpCalls.get())
    }

    @Test fun lowerPlayerDuringDump() {
        modern({ "$oldRecorderLive;rec=unread;aepoch=a:0" }, dumpTakes(3000) { "$lineDump;aepoch=a:0" })
        startDetector()
        pair(10)
        run(3000)
        players(10, 2)
        expectStart(7500)
        assertEquals(2, dumpCalls.get())
        assertFalse(log().contains("audioserver epoch"))
        assertTrue(log().contains("lower player"))
    }

    @Test fun staleDump() {
        var live = "$oldRecorderLive;rec=unread;aepoch=a:0"
        modern({ live }, { "$lineDump;aepoch=a:1" })
        startDetector()
        pair()
        run(3000)
        assertFalse(diag(), detected())
        live = "$oldRecorderLive;rec=unread;aepoch=a:1"
        expectStart(5000)
        assertEquals(2, dumpCalls.get())
    }

    @Test fun busyTail() {
        host(live = { oldRecorderLive }, dump = dumpTakes(8000) { blindDump })
        startDetector()
        pair()
        run(3000)
        players()
        run(500)
        pair(2)
        run(6800, 100)
        assertEquals(2, dumpCalls.get())
    }

    @Test fun carrierEnds() {
        var up = true
        every { VoipTelephonyGate.mayStartNow(any()) } answers { !up }
        modern({ "$lineLive;aepoch=a:0" })
        startDetector()
        pair()
        run(25000)
        assertFalse(detected())
        up = false
        expectStart(11000)
        assertEquals(7, liveCalls.get())
    }

    @Test fun oldBinder() {
        val service = host(live = { oldRecorderLive }, dump = { blindDump })
        every { service.recorderApiLevel() } returns 5
        startDetector()
        pair()
        run(45000)
        assertTrue(dumpCalls.get() >= 3)
        io.mockk.verify(exactly = 0) { service.voipJudgeRead(any()) }
        io.mockk.verify(exactly = 1) { service.recorderApiLevel() }
        assertTrue(VoipJudgeHistory.state.memo.isEmpty())
    }
}
