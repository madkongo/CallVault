/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.data.voip.VoipTelecomDeclared
import com.baba.callvault.data.voip.VoipAnswerSignal
import com.baba.callvault.system.storage.SafHelper
import org.robolectric.util.ReflectionHelpers
import io.mockk.every
import io.mockk.mockkObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipFormationTest : VoipJudgeRigBase() {
    private val audio get() = lineDump.replace(lineUid.toString(), otherUid.toString()).replace(lineApp, otherApp)
    private var tel = "empty"
    private var reads = 0
    private val calls = AtomicInteger()
    private val terminal = CountDownLatch(1)
    @Volatile private var requestAtStart: StartRequest? = null
    @Volatile private var liveAtService = false
    @Volatile private var started = false

    private fun room(dump: () -> String? = { audio }) {
        mockkObject(VoipTelecomDeclared)
        every { VoipTelecomDeclared.declares(any(), otherApp) } returns true
        every { VoipTelephonyGate.managedCallInProgress(any()) } returns false
        val service = host(dump = dump)
        every { service.voipCallCandidates(any(), true) } answers {
            reads++
            otherLive.replace("tel=not-read", "tel=$tel")
        }
        every { service.startVoipRecording(any(), any(), any()) } answers {
            calls.incrementAndGet()
            liveAtService = requestAtStart?.isLive?.invoke() == true
            true
        }
        every { VoipRecordingCoordinator.startFromWorker(any(), any()) } answers {
            val request = secondArg<StartRequest>()
            requestAtStart = request
            val live = request.episode > 0 && request.viaNormalMode && request.isLive() &&
                request.endsAtPost == VoipRecordingCoordinator.callEndCount
            callOriginal().also {
                started = live && it == VoipRecordingCoordinator.StartResult.STARTED
                terminal.countDown()
            }
        }
        startDetector()
        pair()
    }

    private fun refused() {
        assertFalse(diag(), detected())
        val notifications = context.getSystemService(android.app.NotificationManager::class.java)
        assertNull(org.robolectric.Shadows.shadowOf(notifications).getNotification(VoipRecordPrompt.NOTIFICATION_ID))
        assertEquals(1L, terminal.count)
        assertEquals(0, calls.get())
    }

    private fun recorded() {
        assertTrue(diag(), detected())
        val worker = org.robolectric.util.ReflectionHelpers.getField<VoipStartWorker>(checkNotNull(detector), "startWorker")
        org.robolectric.Shadows.shadowOf(checkNotNull(worker.looperForTest())).idle()
        assertTrue(diag(), terminal.await(5, TimeUnit.SECONDS))
        assertTrue(diag(), liveAtService)
        assertTrue(diag(), started)
        assertTrue(VoipRecordingCoordinator.isRecording)
        val before = dumpCalls.get()
        run(2000)
        assertEquals(before, dumpCalls.get())
        assertEquals(1, calls.get())
        assertEquals(1, log().lines().count { "normal-mode app call detected" in it })
    }

    @Test fun askNeedsRecordTap() {
        com.baba.callvault.data.AppPreferences(context).setVoipAutoStartEnabled(false)
        room()
        run(3000)
        refused()
        tel = "unread"
        run(1000)
        val watcher = checkNotNull(detector)
        val worker = ReflectionHelpers.getField<VoipStartWorker>(watcher, "startWorker")
        org.robolectric.Shadows.shadowOf(checkNotNull(worker.looperForTest())).idle()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        val notifications = context.getSystemService(android.app.NotificationManager::class.java)
        assertNotNull(org.robolectric.Shadows.shadowOf(notifications).getNotification(VoipRecordPrompt.NOTIFICATION_ID))
        assertEquals(0, calls.get())
        watcher.onRecordTap()
        recorded()
    }

    @Test fun endedBeforeCoordinator() {
        room()
        val pending = io.mockk.slot<StartRequest>()
        every { VoipRecordingCoordinator.startFromWorker(any(), capture(pending)) } returns
            VoipRecordingCoordinator.StartResult.NOT_STARTED
        run(3000)
        tel = otherApp
        run(1000)
        val worker = ReflectionHelpers.getField<VoipStartWorker>(checkNotNull(detector), "startWorker")
        org.robolectric.Shadows.shadowOf(checkNotNull(worker.looperForTest())).idle()
        assertTrue(diag(), pending.isCaptured)
        io.mockk.unmockkObject(VoipRecordingCoordinator)
        // Deliver the actual worker request after the episode's live predicate has gone false.
        val ended = pending.captured.copy(isLive = { false })
        val result = VoipRecordingCoordinator.startFromWorker(context, ended)
        assertEquals(VoipRecordingCoordinator.StartResult.NOT_STARTED, result)
        assertEquals(0, calls.get())
        assertFalse(VoipRecordingCoordinator.isRecording)
    }

    @Test fun lateExclusionDiscardsBeforePublication() {
        mockkObject(SafHelper)
        room()
        run(3000)
        tel = otherApp
        run(1000)
        recorded()
        val capture = ReflectionHelpers.getField<SafHelper.SafResult>(VoipRecordingCoordinator, "pending")
        val staged = checkNotNull(capture.stagingFile)
        assertTrue(staged.exists())
        val job = ReflectionHelpers.getField<kotlinx.coroutines.Job>(VoipRecordingCoordinator, "lateAppJob")
        val excluded = CallAppIdentity.Verdict(
            CallAppIdentity.Identity(CallAppIdentity.Kind.CONFIRMED, CallAppIdentity.App(otherUid, otherApp), null),
            otherApp, false, false, "confirmed")
        every { VoipIdentityReader.read(any(), any(), any(), any(), any()) } returns excluded
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(12000L) { job.join() } }
        assertFalse(VoipRecordingCoordinator.isRecording)
        assertFalse(staged.exists())
        assertTrue(diag(), log().contains("found during the call, is switched off"))
        io.mockk.verify(exactly = 0) {
            SafHelper.publishStagedRecording(any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun identicalReturn() {
        room()
        run(9000)
        assertEquals(5, reads)
        players()
        run(1000)
        players(1)
        run(1750)
        assertEquals(5, reads)
        run(500)
        assertEquals(6, reads)
        refused()
        tel = otherApp
        run(1500)
        recorded()
    }

    @Test fun nullBetweenReads() {
        room { if (dumpCalls.get() == 2) null else audio }
        run(4500)
        refused()
        tel = otherApp
        run(1000)
        recorded()
    }

    @Test fun mismatchThenUnread() {
        tel = lineApp
        room()
        run(4250)
        assertEquals(2, reads)
        refused()
        tel = "unread"
        run(1250)
        recorded()
    }

    @Test fun unreadSecond() {
        room()
        run(3000)
        refused()
        tel = "unread"
        run(1000)
        recorded()
    }

    @Test fun unreadSixth() {
        room()
        run(11000)
        assertEquals(5, reads)
        refused()
        tel = "unread"
        run(1500)
        assertEquals(6, reads)
        recorded()
    }

    @Test fun acceptedFallbackClearsRemovedAppProof() = kotlinx.coroutines.test.runTest {
        val removed = "com.example.removed"
        assertTrue(VoipAnswerSignal.learn(context, removed))
        tel = lineApp
        room { audio.substringBefore("  riid") }
        run(3000)
        refused()
        val worker = ReflectionHelpers.getField<VoipStartWorker>(checkNotNull(detector), "startWorker")
        org.robolectric.Shadows.shadowOf(checkNotNull(worker.looperForTest())).idle()
        assertTrue(VoipAnswerSignal.proven(context, removed))
        tel = otherApp
        run(1500)
        recorded()
        assertTrue(VoipJudgeHistory.state.memo.isEmpty())
        org.robolectric.Shadows.shadowOf(context.packageManager).installPackage(
            android.content.pm.PackageInfo().apply { packageName = removed })
        val plan = VoipAnswerHold.plan(context, true, removed, true)
        assertEquals(VoipAnswerHold.Plan.LEARN, plan)
        val host = io.mockk.mockk<VoipAnswerHoldLoop.Host>(relaxed = true)
        every { host.isLive() } returns true
        every { host.poll() } returns VoipAnswerPoll.Result.Done(null, 0)
        var clock = 0L
        VoipAnswerHoldLoop(host, normalMode = true) { clock.also { clock += VoipAnswerHold.MAX_HOLD_MS } }
            .run(learnOnly = plan == VoipAnswerHold.Plan.LEARN)
        io.mockk.verify(exactly = 0) { host.setHeld(any()) }
    }

    @Test fun onlyCleanAbsence() {
        val player = audio.substringBefore("  riid")
        val rows = listOf(audio.replace("uid:$otherUid", "uid:bad"), player + "riid 1; active? true",
            player + player.replace(otherUid.toString(), "19999"),
            player.padEnd(com.baba.callvault.server.DiagnosticDumps.DUMP_MAX_CHARS, ' '))
        tel = otherApp
        room { rows.getOrNull(dumpCalls.get() - 1) ?: player }
        run(7500)
        refused()
        run(1000)
        recorded()
        assertTrue(VoipJudgeHistory.state.memo.isEmpty())
    }

    @Test fun explicitSplitStaysRefused() {
        tel = otherApp
        room { audio.replace("uid:$otherUid", "uid:$lineUid").replace("pack:$otherApp", "pack:$lineApp") }
        run(15000)
        refused()
        assertEquals(1, dumpCalls.get())
        assertEquals(0, reads)
    }

    @Test fun wrongAndUnreadCannotSupplyMissingOwner() {
        tel = lineApp
        room { audio.substringBefore("  riid") }
        run(3000)
        refused()
        tel = "unread"
        run(3000)
        refused()
        tel = otherApp
        run(1000)
        recorded()
    }

    @Test fun churnKeepsSlowDeadline() {
        host(dump = { null })
        startDetector()
        pair()
        run(11000, 250, each = { players(1) })
        assertEquals(5, dumpCalls.get())
        run(1000)
        assertEquals(6, dumpCalls.get())
        run(19500)
        assertEquals(6, dumpCalls.get())
        run(500)
        assertEquals(7, dumpCalls.get())
    }

    @Test fun failedGetterDoesNotBreakContinuity() {
        host(live = { lineRecordingOnly })
        val active = startDetector()
        pair()
        run(8250)
        val manager = io.mockk.spyk(am)
        org.robolectric.util.ReflectionHelpers.setField(active, "audioManager", manager)
        every { manager.activePlaybackConfigurations } throws SecurityException()
        players(1)
        run(500)
        org.robolectric.util.ReflectionHelpers.setField(active, "audioManager", am)
        players(1)
        run(2500)
        assertEquals(5, liveCalls.get())
        run(1000)
        assertEquals(6, liveCalls.get())
    }

    private fun heldRoom(dump: () -> String) {
        com.baba.callvault.data.AppPreferences(context).setVoipAutoStartEnabled(false)
        room(dump)
        run(500)
        VoipRecordPrompt.show(context, null)
        checkNotNull(detector).onRecordTap()
        run(10000)
        assertEquals(diag(), 5, reads)
        assertTrue(diag(), log().contains("the tap stays held"))
    }

    private fun requireFreshAnswer(prompt: Boolean) {
        run(6500)
        assertTrue(diag(), detected())
        val worker = ReflectionHelpers.getField<VoipStartWorker>(checkNotNull(detector), "startWorker")
        org.robolectric.Shadows.shadowOf(checkNotNull(worker.looperForTest())).idle()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertNull(diag(), requestAtStart)
        assertEquals(0, calls.get())
        assertFalse(VoipRecordingCoordinator.isRecording)
        if (prompt) {
            val manager = context.getSystemService(android.app.NotificationManager::class.java)
            assertNotNull(diag(), org.robolectric.Shadows.shadowOf(manager).getNotification(VoipRecordPrompt.NOTIFICATION_ID))
        }
    }

    private fun switchOwner(overlap: Boolean, excluded: Boolean) {
        var current = audio
        if (excluded) com.baba.callvault.data.AppPreferences(context).setVoipExcludedPackages(setOf(lineApp))
        heldRoom { current }
        if (overlap) {
            players(1, 2)
            recordings(1, 2)
            run(250)
            pair(2)
        }
        current = lineDump
        tel = lineApp
        requireFreshAnswer(!excluded)
    }

    @Test fun overlappingOwnerNeedsConsent() = switchOwner(true, false)
    @Test fun excludedOwnerCannotInheritConsent() = switchOwner(true, true)
    @Test fun changedOwnerWithSameIdsNeedsConsent() = switchOwner(false, false)

    @Test fun changedTracksLoseConsentEvenForSameOwner() {
        heldRoom { audio }
        pair(2)
        tel = otherApp
        requireFreshAnswer(true)
    }

    @Test fun withdrawnTapCannotStart() {
        heldRoom { audio }
        VoipRecordPrompt.cancel(context)
        tel = otherApp
        requireFreshAnswer(true)
    }

    @Test fun unchangedTapCanStartLate() {
        heldRoom { audio }
        tel = otherApp
        run(3000)
        recorded()
        assertTrue(checkNotNull(requestAtStart).manual)
    }
}
