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
class VoipJudgeTelGateRigTest : VoipJudgeRigBase() {
    private val trust get() = VoipTelGateTrust.get(context) {}
    private var registered = false
    private var gate = "none"
    private val freshAt = mutableListOf<Long>()
    private var gates = 0
    private var lostReply = false
    private var unread = false
    private val fp = VoipTelGateTrust.buildKey(android.os.Build.FINGERPRINT, android.os.Build.VERSION.INCREMENTAL, android.os.Build.TIME)

    private fun room(trusted: Boolean = false, dump: Boolean = false, epoch: String = "aa:0") {
        io.mockk.mockkObject(com.baba.callvault.data.voip.VoipTelecomDeclared)
        every { com.baba.callvault.data.voip.VoipTelecomDeclared.declares(any(), otherApp) } returns true
        every { VoipTelephonyGate.managedCallInProgress(any()) } returns false
        if (trusted) VoipTelGateTrust.PrefsStore(context).writeTrusted(fp)
        val owners = lineDump.replace(lineUid.toString(), otherUid.toString()).replace(lineApp, otherApp)
        // Bound a broken scheduler too. If two reads start in the same looper instant,
        // let the second one finish live so the test can report the excess read.
        var lastReadAt = Long.MIN_VALUE
        modern({
            val at = now()
            val answer = if (dump && at != lastReadAt) oldRecorderLive else otherLive
            lastReadAt = at
            "$answer;rec=unread;aepoch=$epoch"
        }, { "$owners;aepoch=$epoch" }) { flags ->
            gates++
            val fresh = flags and VoipJudgeRead.TELECOM_FRESH != 0 || gate != "none"
            if (fresh) freshAt += now()
            val app = if (unread) "unread" else if (fresh && registered) otherApp else "empty"
            val self = if (app == otherApp) app else "-"
            if (lostReply) "" else otherLive.replace("tel=not-read", "tel=$app") + ";tgate=$gate;tongoing=$self;tself=$self;tmanaged=0;aepoch=$epoch"
        }
        startDetector()
        pair()
    }

    @Test fun contextNeedsCurrentStamp() {
        room()
        run(3000)
        lostReply = true
        run(1500)
        assertFalse(diag(), detected())
        assertEquals(1, liveCalls.get())
        lostReply = false
        registered = true
        expectStart(1000)
        assertEquals(2, liveCalls.get())
    }

    @Test fun linkedUnreadWithProof() {
        room()
        run(3000)
        unread = true
        expectStart(1000)
        assertEquals(1, liveCalls.get())
    }

    @Test fun twoCallsDistrust() {
        registered = true
        room(trusted = true)
        repeat(2) { call ->
            val started = now()
            run(19500)
            assertFalse(diag(), detected())
            expectStart(1000)
            val worker = org.robolectric.util.ReflectionHelpers.getField<VoipStartWorker>(checkNotNull(detector), "startWorker")
            org.robolectric.Shadows.shadowOf(checkNotNull(worker.looperForTest())).idle()
            assertEquals(call + 1, freshAt.size)
            assertTrue(freshAt.last() - started in 20000L..20500L)
            val count = gates
            run(12000)
            assertEquals(count, gates)
            if (call == 0) {
                assertEquals(VoipTelGateTrust.State.TRUSTED, trust.state())
                players(); recordings()
                run(15000)
                priorDetections = 1
                pair(2)
            }
        }
        assertEquals(VoipTelGateTrust.State.DISTRUSTED, trust.state())
    }

    @Test fun uncalibratedHour() {
        room()
        run(3_600_000, 500)
        assertEquals(1, liveCalls.get())
        assertEquals(gates, freshAt.size)
        assertTrue("started $gates", gates in 360..365)
        assertEquals(VoipTelGateTrust.State.UNCALIBRATED, trust.state())
        registered = true
        players(1, 2)
        expectStart(8000)
    }

    @Test fun rechecksAndContext() {
        room(trusted = true, dump = true)
        run(120000)
        assertEquals(2, freshAt.size)
        assertTrue(freshAt.last() - freshAt.first() >= 10000)
        assertEquals(1, dumpCalls.get())
        registered = true
        gate = "in"
        expectStart(11000)
        assertEquals(1, dumpCalls.get())
    }

    @Test fun deferredRecheckWaitsForDumpFloor() {
        room(trusted = true, dump = true, epoch = "aa:unlinked")
        run(19_500)
        assertEquals(6, dumpCalls.get())
        val before = liveCalls.get()
        run(11_500)
        // The check at 20 s needs owners, but the first slow dump at 12 s set a 20 s floor.
        assertEquals(before + 1, liveCalls.get())
        assertEquals(6, dumpCalls.get())
        assertTrue(freshAt.isEmpty())
        run(1500)
        assertEquals(7, dumpCalls.get())
        assertEquals(1, freshAt.size)
    }

    @Test fun unreadGateLag() {
        gate = "unread"
        room(trusted = true)
        run(3000)
        registered = true
        expectStart(2500)
        assertEquals(2, freshAt.size)
    }

    @Test fun dumpLag() {
        gate = "in"
        room(dump = true)
        run(3000)
        registered = true
        expectStart(2500)
        assertEquals(1, dumpCalls.get())
    }

    @Test fun trustedChurn() {
        room(trusted = true)
        repeat(720) {
            run(4000, 500)
            players()
            run(1000)
            pair(it + 2)
        }
        assertEquals(720, liveCalls.get())
        assertEquals(1080, gates)
        assertTrue(freshAt.isEmpty())
    }

    @Test fun distrustedChurn() {
        VoipTelGateTrust.PrefsStore(context).writeDistrusted(fp)
        room()
        repeat(120) {
            run(4000, 500)
            players()
            run(1000)
            pair(it + 2)
        }
        registered = true
        expectStart(8000)
        assertEquals(gates, freshAt.size)
        assertTrue(gates >= 121)
    }
}
