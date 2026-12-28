/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.data.AppPreferences
import io.mockk.every
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipJudgeRecoveryTest : VoipJudgeRigBase() {
    @Test fun partialOwnersRetryAcrossGap() {
        org.robolectric.Shadows.shadowOf(context.packageManager).setPackagesForUid(lineUid)
        modern({ "$bothLive;aepoch=a:0" })
        startDetector()
        pair()
        run(3000)
        assertTrue(diag(), VoipJudgeHistory.state.memo.isEmpty())
        players()
        run(1000)
        org.robolectric.Shadows.shadowOf(context.packageManager).setPackagesForUid(lineUid, lineApp)
        players(1)
        expectStart(5000)
    }

    @Test fun partialOwnersRetryWithoutCallback() {
        org.robolectric.Shadows.shadowOf(context.packageManager).setPackagesForUid(lineUid)
        modern({ "$bothLive;aepoch=a:0" })
        startDetector()
        pair()
        run(3000)
        org.robolectric.Shadows.shadowOf(context.packageManager).setPackagesForUid(lineUid, lineApp)
        expectStart(5000)
    }

    @Test fun parkedAnswerFromReplacedHost() {
        host(live = { oldRecorderLive }, dump = dumpTakes(3000) { lineDump })
        startDetector()
        pair()
        run(3000)
        players()
        run(3000)
        host(live = { otherLive })
        players(1)
        run(3500)
        assertFalse(diag(), detected())
        assertEquals(0, startsHeld.get())
        assertEquals(2, liveCalls.get())
    }

    @Test fun hostReadyDuringPause() {
        host(live = { throw android.os.DeadObjectException() })
        startDetector()
        pair()
        run(16000)
        players()
        run(500)
        host(live = { lineLive })
        VoipJudgePull.hostConnected()
        run(500)
        val before = liveCalls.get()
        players(1)
        expectStart(2500)
        assertEquals(before + 1, liveCalls.get())
    }

    @Test fun settledTapCannotAnswerJoin() {
        AppPreferences(context).setVoipAutoStartEnabled(false)
        var answer = otherLive
        modern({ "$answer;aepoch=a:0" })
        val watcher = startDetector()
        pair()
        run(3000)
        assertEquals(1, VoipJudgeHistory.state.memo.size)
        VoipRecordPrompt.show(context, null)
        watcher.onRecordTap()
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        assertNull(org.robolectric.Shadows.shadowOf(manager).getNotification(VoipRecordPrompt.NOTIFICATION_ID))
        run(11000)
        answer = bothLive
        players(1, 2)
        recordings(1, 2)
        expectStart(3500)
        // The decision runs on the start worker, which posts the offer back to main.
        val worker = org.robolectric.util.ReflectionHelpers.getField<VoipStartWorker>(watcher, "startWorker")
        org.robolectric.Shadows.shadowOf(checkNotNull(worker.looperForTest())).idle()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(diag(), 0, startsHeld.get())
        assertFalse(log().contains("answers the prompt; no second prompt"))
        assertNotNull(org.robolectric.Shadows.shadowOf(manager).getNotification(VoipRecordPrompt.NOTIFICATION_ID))
    }

    @Test fun parkedTelecomMustStillBeLive() {
        io.mockk.mockkObject(com.baba.callvault.data.voip.VoipTelecomDeclared)
        every { com.baba.callvault.data.voip.VoipTelecomDeclared.declares(any(), otherApp) } returns true
        every { VoipTelephonyGate.managedCallInProgress(any()) } returns false
        val owners = lineDump.replace(lineUid.toString(), otherUid.toString()).replace(lineApp, otherApp)
        var registered = true
        var reads = 0
        modern({ "$oldRecorderLive;rec=unread;aepoch=a:0" }, dumpTakes(3000) { "$owners;aepoch=a:0" }) {
            reads++
            val owner = if (registered) otherApp else "empty"
            otherLive.replace("tel=not-read", "tel=$owner") + ";tgate=in;tongoing=-;tself=-;tmanaged=0;aepoch=a:0"
        }
        startDetector()
        pair()
        run(3000)
        players()
        run(3000)
        assertEquals(1, reads)
        registered = false
        players(1)
        run(6500)
        assertFalse(diag(), detected())
        assertEquals(0, startsHeld.get())
        assertTrue(reads >= 2)
    }

    @Test fun failedLaunchConsumesNothing() {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val clock = VoipJudgeClock(handler, Runnable {})
        val driver = VoipJudgeDriver(clock, handler) {}
        val service = host()
        driver.observe(VoipJudgeSignal.Sig("p=1;r=1/7", 1, 1, 0))
        driver.candidateFormed()
        run(2000)
        repeat(6) {
            assertNull(driver.start(service) { error("worker unavailable") })
            assertTrue(driver.busySlots.isEmpty())
            assertTrue(VoipJudgeHistory.state.dispatches.isEmpty())
            assertEquals(0, driver.candidate.fastTries)
            val delay = checkNotNull(clock.dueAtOrNull()) - now()
            assertEquals(if (it < 4) 1500L else if (it == 4) 10000L else 20000L, delay)
            run(delay, delay)
        }
        driver.candidateEnded()
    }

    @Test fun busyKeepsOrdinaryRetry() {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val driver = VoipJudgeDriver(VoipJudgeClock(handler, Runnable {}), handler) {}
        val service = host()
        driver.observe(VoipJudgeSignal.Sig("p=1;r=1/7", 1, 1, 0))
        driver.candidateFormed()
        run(3000, 1000)
        driver.candidate.fresh = null
        driver.candidate.slowAt = now()
        val plan = checkNotNull(driver.start(service) {})
        val read = VoipOwnersReader.Result(null, VoipOwnersReader.Source.Live, false, false, dump = VoipOwnersReader.DumpOutcome.BUSY)
        val answer = VoipJudgeLookup.Answer(read, emptySet(), emptySet(), null)
        driver.complete(plan.tag, answer, service)
        driver.accept(plan.tag, answer)
        driver.verdict(plan.tag, answer, null, true)
        assertFalse(driver.candidate.final)
        assertTrue(driver.candidate.slowAt > now())
        driver.candidateEnded()
    }

    @Test fun replacementAfterMissingPlayer() {
        every { VoipTelephonyGate.managedCallInProgress(any()) } returns false
        host(dump = { lineDump.substringAfter("flags=0x800") })
        val watcher = startDetector()
        pair()
        run(33000)
        assertEquals(diag(), 7, dumpCalls.get())
        repeat(2) { VoipJudgePull.hostConnected() }
        run(1000)
        assertEquals(7, VoipJudgeHistory.state.dispatches.size)
        val replacement = host(live = { lineLive })
        val starts = java.util.concurrent.atomic.AtomicInteger()
        every { replacement.startVoipRecording(any(), any(), any()) } answers { starts.incrementAndGet(); true }
        every { VoipRecordingCoordinator.startFromWorker(any(), any()) } answers { callOriginal() }
        repeat(2) { VoipJudgePull.hostConnected() }
        run(24000, done = { detected() })
        assertTrue(diag(), detected())
        val worker = org.robolectric.util.ReflectionHelpers.getField<VoipStartWorker>(watcher, "startWorker")
        org.robolectric.Shadows.shadowOf(checkNotNull(worker.looperForTest())).idle()
        assertTrue(diag(), VoipRecordingCoordinator.isRecording)
        assertEquals(1, starts.get())
        assertEquals(8, VoipJudgeHistory.state.dispatches.size)
    }

    @Test fun duplicateReadyCannotRefillStartup() {
        host(dump = { lineDump.substringAfter("flags=0x800") })
        startDetector()
        pair()
        run(34000)
        host(dump = { lineDump.substringAfter("flags=0x800") })
        run(15000, each = { VoipJudgePull.hostConnected() })
        assertEquals(diag(), 8, VoipJudgeHistory.state.dispatches.size)
        assertEquals(8, dumpCalls.get())
    }
}
