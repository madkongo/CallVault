/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.VoipJudgeRead
import io.mockk.verify
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipJudgeRecorderRigTest : VoipJudgeRigBase() {
    private val otherDump = lineDump.replace(lineUid.toString(), otherUid.toString()).replace(lineApp, otherApp)
    private var holders = "$otherUid:$otherApp"
    private var owner: String? = otherDump
    private var live = oldRecorderLive

    private fun warmUp(source: String = "poll", dump: () -> String? = { owner }) = modern(
        { "$live;rec=$holders;recsrc=$source;aepoch=a:0" },
        { dump()?.let { "$it;aepoch=a:0" } },
    ).also {
        startDetector()
        pair()
        run(4000)
        assertEquals(0, startsHeld.get())
        players()
        run(2000)
    }

    private fun assertOneStart() {
        val worker = ReflectionHelpers.getField<VoipStartWorker>(checkNotNull(detector), "startWorker")
        shadowOf(checkNotNull(worker.looperForTest())).idle()
        assertEquals(diag(), 1, startsHeld.get())
    }

    private fun shortCall(id: Int = 2) {
        owner = lineDump
        pair(id)
        run(1750)
        assertEquals(0, startsHeld.get())
        run(1000)
        assertOneStart()
        run(7250)
        players()
        assertOneStart()
    }

    @Test fun stalePoll() {
        warmUp()
        shortCall()
        assertEquals(2, dumpCalls.get())
        assertEquals("no confirmation read", 2, liveCalls.get())
    }

    @Test fun stalePush() {
        warmUp("push")
        shortCall()
        assertEquals(2, dumpCalls.get())
    }

    @Test @Config(sdk = [30, 31]) fun emptyAfterPlatformRecorder() {
        owner = otherDump + "  riid 2; active? true\n    rec ... source client=VOICE_COMMUNICATION -- uid:1041 -- session:2\n"
        warmUp()
        holders = "-"
        shortCall()
        assertEquals(2, dumpCalls.get())
    }

    @Test fun liveNeedsNeitherHoldersNorDump() {
        live = otherLive
        val service = warmUp()
        live = lineLive
        shortCall()
        assertEquals(0, dumpCalls.get())
        verify(exactly = 2) { service.voipJudgeRead(0) }
    }

    @Test fun unknownHoldersAndSharedUid() {
        shadowOf(context.packageManager).setPackagesForUid(otherUid, otherApp, "com.example.shared")
        warmUp()
        holders = "unread"
        shortCall()
        assertEquals(2, dumpCalls.get())
    }

    @Test fun nullThenRecovery() {
        warmUp()
        owner = null
        pair(2)
        run(2500)
        assertEquals(2, dumpCalls.get())
        assertEquals(0, startsHeld.get())
        owner = lineDump
        run(1500)
        assertOneStart()
        assertEquals(3, dumpCalls.get())
    }

    @Test fun throwingDumpThenRecovery() {
        warmUp { if (dumpCalls.get() == 2) error("host failed") else owner }
        owner = lineDump
        pair(2)
        run(2500)
        assertEquals(2, dumpCalls.get())
        assertEquals(0, startsHeld.get())
        run(1500)
        assertOneStart()
        assertEquals(3, dumpCalls.get())
    }

    @Test fun malformedDumpRetriesDuringStartup() {
        warmUp()
        owner = "unrecognised audio rows"
        pair(2)
        run(2500)
        assertEquals(2, dumpCalls.get())
        assertEquals(0, startsHeld.get())
        owner = lineDump
        run(2000)
        assertOneStart()
        assertEquals(3, dumpCalls.get())
    }

    @Test fun timeoutThenBusyThenRecovery() {
        val returned = java.util.concurrent.CountDownLatch(1)
        warmUp {
            if (dumpCalls.get() == 2) {
                dumpHangs().invoke()
                returned.countDown()
            }
            owner
        }
        try {
            VoipOwnersReader.dumpCapMs = 100L
            pair(2)
            run(4500)
            assertEquals(2, dumpCalls.get())
            assertEquals(0, startsHeld.get())
            assertTrue(log().contains("recorder host did not answer"))
            owner = lineDump
            release.countDown()
            assertTrue(returned.await(5, java.util.concurrent.TimeUnit.SECONDS))
            run(3000)
            assertOneStart()
            assertEquals(3, dumpCalls.get())
        } finally {
            release.countDown()
            VoipOwnersReader.dumpCapMs = VoipOwnersReader.DUMP_CAP_MS
        }
    }

    @Test fun deadlineCrossedInFlight() {
        val delayed = dumpTakes(5000) { null }
        host(live = { oldRecorderLive }, dump = { if (dumpCalls.get() == 5) delayed() else null })
        startDetector()
        pair()
        run(12750)
        assertEquals(5, dumpCalls.get())
        run(500)
        assertEquals(6, dumpCalls.get())
        run(19000)
        assertEquals(6, dumpCalls.get())
        run(1250)
        assertEquals(7, dumpCalls.get())
    }

    @Test fun missingOwnersThenJoin() {
        warmUp()
        owner = null
        pair(2)
        run(65000)
        assertEquals("warmup plus five startup checks and slow checks at 12 and 32", 8, dumpCalls.get())
        assertEquals(0, startsHeld.get())
        owner = lineDump
        players(2, 3)
        run(3000)
        assertOneStart()
        assertEquals(9, dumpCalls.get())
    }

    @Test fun nonCallingHour() {
        val service = warmUp()
        val before = dumpCalls.get()
        repeat(720) {
            pair(it + 2)
            run(4000, 500)
            players()
            run(1000)
        }
        assertEquals(720, dumpCalls.get() - before)
        assertEquals(0, startsHeld.get())
        assertTrue(liveCalls.get() in 721..873)
        shortCall(800)
        assertEquals(before + 721, dumpCalls.get())
        verify(exactly = 0) { service.voipJudgeRead(match { it and VoipJudgeRead.REC_OPS != 0 }) }
        assertEquals(1, log().lines().count { "judge hour" in it })
    }
}
