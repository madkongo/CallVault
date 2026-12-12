/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.server.DebugFaults
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.TranscriptionParking.HoldReason
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * G10 §11 C `HoldReleaseTest`: CALL, HOT and SAVER holds; the events release them; the fallback check is fixed at 15 min
 * (initial delay, not back-off); the SAVER sweep uses its own REPLACE name; Saver off cancels the charger retry; the
 * app-start re-check. Through the real worker (its start-of-run read, before the gate), the real store, the real kick and a
 * test WorkManager; the platform reads come from the debug hooks (tx_call_up, tx_thermal, tx_saver), as on run E5.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HoldReleaseTest {

    @get:Rule val workManagerRule = IsolatedWorkManagerRule()
    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "call.ogg"

    @Before
    fun setUp() {
        reset()
        QueueTestKit.startWorkManager(workManagerRule)
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AFTER_EACH_CALL)
        TranscriptionWorker.afterCallSimSkip = { _, _, _ -> false }
    }

    @After
    fun tearDown() = reset()

    private fun reset() {
        QueueTestKit.reset(context)
        TranscriptionHolds.Listeners.resetForTest(context)
        TranscriptionHolds.heldCheckEnqueue = defaultHeldCheck
        TranscriptionHolds.heldCheckRunning = defaultRunning
        TranscriptionHolds.nowMs = { System.currentTimeMillis() }
        TranscriptionHolds.yieldsNow = defaultYieldsNow
        StaleCallSignal.read = { com.baba.callvault.services.recording.CallActivity.readDetailed(it) }
        com.baba.callvault.services.recording.VoipArmState.resetForTest()
        com.baba.callvault.services.recording.SharedStatusNotice.release(com.baba.callvault.services.recording.SharedStatusNotice.Owner.CARRIER)
        shadowOf(context.getSystemService(android.telephony.TelephonyManager::class.java)).setCallState(android.telephony.TelephonyManager.CALL_STATE_IDLE)
        context.getSharedPreferences(RunYield.EpisodeStore.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        PassCheckpoint.root(context).deleteRecursively()
        RunYield.reader = RunYield::readPlatform
        DebugFaults.readForTest = null
    }

    /** The production seams, captured once per class (never from an instance a seam-changing test may precede). */
    private companion object {
        val defaultHeldCheck = TranscriptionHolds.heldCheckEnqueue
        val defaultRunning = TranscriptionHolds.heldCheckRunning
        val defaultYieldsNow = TranscriptionHolds.yieldsNow
    }

    private fun faults(value: String?) { DebugFaults.readForTest = { value } }

    private fun afterCallWorker() = TestListenableWorkerBuilder<TranscriptionWorker>(context)
        .setInputData(workDataOf(TranscriptionWorker.KEY_DISPLAY_NAME to name, TranscriptionWorker.KEY_AFTER_CALL to true)).build()

    private fun tapWorker() = TestListenableWorkerBuilder<TranscriptionWorker>(context)
        .setInputData(workDataOf(TranscriptionWorker.KEY_DISPLAY_NAME to name, TranscriptionWorker.KEY_USER_REQUESTED to true)).build()

    private fun sweepWorker() = TestListenableWorkerBuilder<TranscriptionWorker>(context)
        .setTags(listOf(TranscriptionScheduler.TAG_RUN, TranscriptionScheduler.TAG_PERIODIC)).build()

    private fun held() = TranscriptionParking.all(context)
    private fun parkedWork(key: String) = QueueTestKit.infos(context, TranscriptionScheduler.PARKED_WORK_PREFIX + key)
    private fun waiting(key: String) = parkedWork(key).filter { it.state == WorkInfo.State.ENQUEUED }
    private val afterCallKey = TranscriptionParking.keyOf(name, afterCall = true)
    private val tapKey = TranscriptionParking.keyOf(name, afterCall = false)

    // ── The holds ────────────────────────────────────────────────────────────────────────────

    @Test
    fun `a call holds an after-call run with no work and a fixed 15 min check, not a back-off retry`() = runBlocking {
        faults("tx_call_up=true")

        assertEquals(ListenableWorker.Result.success(), afterCallWorker().doWork())

        val record = held().single()
        assertEquals(HoldReason.CALL, record.holdReason)
        assertEquals(afterCallKey, record.key)
        assertTrue("no work while a call holds it", parkedWork(afterCallKey).isEmpty())
        val check = QueueTestKit.infos(context, TranscriptionHolds.HELD_CHECK_WORK_NAME).single()
        assertEquals(WorkInfo.State.ENQUEUED, check.state)
        assertEquals(TimeUnit.MINUTES.toMillis(15), check.initialDelayMillis)

        // A second hold keeps the waiting check (KEEP): one check, the same one.
        assertEquals(ListenableWorker.Result.success(), afterCallWorker().doWork())
        assertEquals(listOf(check.id), QueueTestKit.infos(context, TranscriptionHolds.HELD_CHECK_WORK_NAME).map { it.id })
    }

    @Test
    fun `heat holds an after-call run but never a tap, which yields only to a call`() = runBlocking {
        faults("tx_thermal=4")
        assertEquals(ListenableWorker.Result.success(), afterCallWorker().doWork())
        assertEquals(HoldReason.HOT, held().single().holdReason)

        // A tap on a hot phone goes on (no model in the test: it is held for one, a MODEL hold, not a heat hold).
        assertEquals(ListenableWorker.Result.success(), tapWorker().doWork())
        assertEquals(setOf(afterCallKey, tapKey), held().map { it.key }.toSet())
        assertEquals(HoldReason.MODEL, held().single { it.key == tapKey }.holdReason)
        assertEquals(HoldReason.HOT, held().single { it.key == afterCallKey }.holdReason)

        faults("tx_call_up=true")
        assertEquals(ListenableWorker.Result.success(), tapWorker().doWork())
        assertEquals("the tap's own record, apart from the after-call run's (K3)", setOf(afterCallKey, tapKey), held().map { it.key }.toSet())
        assertEquals(HoldReason.CALL, held().single { it.key == tapKey }.holdReason)
    }

    @Test
    fun `Saver holds an after-call run as work that needs a charger`() = runBlocking {
        faults("tx_saver=on")
        assertEquals(ListenableWorker.Result.success(), afterCallWorker().doWork())

        assertEquals(HoldReason.SAVER, held().single().holdReason)
        assertTrue(waiting(afterCallKey).single().constraints.requiresCharging())
        assertTrue(QueueTestKit.infos(context, TranscriptionHolds.HELD_CHECK_WORK_NAME).isEmpty())
    }

    // ── The events ───────────────────────────────────────────────────────────────────────────

    @Test
    fun `the call-end kick releases a call hold at once`() = runBlocking {
        faults("tx_call_up=true")
        afterCallWorker().doWork()

        faults("tx_call_up=false")
        TranscriptionKick.kick(context, TranscriptionKick.Reason.CALL_END)

        assertTrue(held().isEmpty())
        val work = waiting(afterCallKey).single()
        assertEquals(name, TranscriptionTags.parse(work.tags).name)
        assertFalse(work.constraints.requiresCharging())
    }

    @Test
    fun `the thermal listener's kick releases a heat hold, and a call end does not`() = runBlocking {
        faults("tx_thermal=4")
        afterCallWorker().doWork()

        TranscriptionKick.kick(context, TranscriptionKick.Reason.CALL_END)
        assertEquals("a call end is not the heat's release", HoldReason.HOT, held().single().holdReason)

        faults(null)
        TranscriptionKick.kick(context, TranscriptionKick.Reason.COOLED)
        assertTrue(held().isEmpty())
        assertEquals(1, waiting(afterCallKey).size)
    }

    @Test
    fun `Saver off releases a Saver hold as a plain request, replacing the charger one`() = runBlocking {
        faults("tx_saver=on")
        afterCallWorker().doWork()

        faults(null)
        TranscriptionKick.kick(context, TranscriptionKick.Reason.SAVER_OFF)

        assertTrue(held().isEmpty())
        assertFalse("REPLACE: the request no longer needs a charger", waiting(afterCallKey).single().constraints.requiresCharging())
    }

    // ── The fallback check ───────────────────────────────────────────────────────────────────

    @Test
    fun `the fallback check keeps a hold while the call lasts, queues itself again, and releases after`() = runBlocking {
        faults("tx_call_up=true")
        afterCallWorker().doWork()
        val policies = mutableListOf<ExistingWorkPolicy>()
        TranscriptionHolds.heldCheckEnqueue = { _, policy -> policies += policy }

        assertTrue(TranscriptionHolds.check(context))
        assertEquals(HoldReason.CALL, held().single().holdReason)
        assertTrue("the check never waits on a run (no work yet)", parkedWork(afterCallKey).isEmpty())
        assertEquals("re-queued by itself while it runs", listOf(ExistingWorkPolicy.APPEND_OR_REPLACE), policies)

        faults("tx_call_up=false")
        assertFalse(TranscriptionHolds.check(context))
        assertTrue(held().isEmpty())
        assertEquals(1, waiting(afterCallKey).size)
        assertEquals("nothing left: not queued again", 1, policies.size)
    }

    // ── The sweep ────────────────────────────────────────────────────────────────────────────

    @Test
    fun `the sweep's call hold is its plain retry, its Saver hold its own REPLACE name with a charger, and Saver off swaps them`() = runBlocking {
        faults("tx_call_up=true")
        assertEquals(ListenableWorker.Result.success(), sweepWorker().doWork())
        assertTrue("the sweep writes no record", held().isEmpty())
        val plain = QueueTestKit.infos(context, TranscriptionScheduler.SWEEP_RETRY_WORK_NAME).single()
        assertEquals(WorkInfo.State.ENQUEUED, plain.state)

        faults("tx_saver=on")
        assertEquals(ListenableWorker.Result.success(), sweepWorker().doWork())
        val charger = QueueTestKit.infos(context, TranscriptionHolds.SWEEP_RETRY_CHARGER_WORK_NAME).single()
        assertEquals(WorkInfo.State.ENQUEUED, charger.state)
        assertTrue(charger.constraints.requiresCharging())
        assertFalse("the plain one left by the call is not the charger one", plain.constraints.requiresCharging())

        faults(null)
        TranscriptionKick.kick(context, TranscriptionKick.Reason.SAVER_OFF)
        assertEquals(WorkInfo.State.CANCELLED, QueueTestKit.infos(context, TranscriptionHolds.SWEEP_RETRY_CHARGER_WORK_NAME).single().state)
        assertTrue(QueueTestKit.infos(context, TranscriptionScheduler.SWEEP_RETRY_WORK_NAME).any { it.state == WorkInfo.State.ENQUEUED })
    }

    // ── The app start ────────────────────────────────────────────────────────────────────────

    @Test
    fun `the app start releases a hold whose call ended while the process was dead, and keeps one still in a call`() = runBlocking {
        TranscriptionParking.park(context, TranscriptionParking.Parked(name, null, false, null, afterCall = true, holdReason = HoldReason.CALL))
        TranscriptionParking.park(context, TranscriptionParking.Parked("other.ogg", null, true, null, afterCall = false, holdReason = HoldReason.HOT))
        faults("tx_call_up=false")

        TranscriptionAppStart.run(context)

        assertEquals("a tap is never held for heat, so its old HOT record is released too", emptyList<String>(), held().map { it.key })
        assertEquals(1, waiting(afterCallKey).size)

        TranscriptionParking.park(context, TranscriptionParking.Parked(name, null, false, null, afterCall = true, holdReason = HoldReason.CALL))
        faults("tx_call_up=true")
        TranscriptionAppStart.run(context)
        assertEquals(HoldReason.CALL, held().single().holdReason)
        assertEquals(1, QueueTestKit.infos(context, TranscriptionHolds.HELD_CHECK_WORK_NAME).count { it.state == WorkInfo.State.ENQUEUED })
    }

    // ── The store ────────────────────────────────────────────────────────────────────────────

    @Test
    fun `a record from an older build reads as MOBILE_DATA under its old key and no hold release touches it`() {
        context.getSharedPreferences("cv_transcription_parked", Context.MODE_PRIVATE).edit()
            .putString("n:$name", """{"name":"$name","language":null,"user":false,"service":"groq","afterCall":true}""").commit()

        val old = held().single()
        assertEquals(HoldReason.MOBILE_DATA, old.holdReason)
        assertEquals("n:$name", old.key)

        assertEquals(0, TranscriptionHolds.release(context, TranscriptionHolds.Trigger.CALL_END))
        TranscriptionParking.clearRun(context, TranscriptionParking.Parked(name, null, false, null, afterCall = true))
        assertTrue("the worker's own clear finds it under its old key", held().isEmpty())
    }

    @Test
    fun `a recording's delete clears both kinds' held records`() {
        TranscriptionParking.park(context, TranscriptionParking.Parked(name, null, false, null, afterCall = true, holdReason = HoldReason.CALL))
        TranscriptionParking.park(context, TranscriptionParking.Parked(name, null, true, null, afterCall = false, holdReason = HoldReason.CALL))

        TranscriptionControl.cancelFor(context, listOf(name), TranscriptionControl.Scope.RECORDING)

        assertTrue(held().isEmpty())
    }

    // ── The watch loop ───────────────────────────────────────────────────────────────────────

    @Test
    fun `the watch reads a call every 5th tick and heat only at a pass boundary`() {
        val token = RunToken(RunKind.SWEEP, name, RunEngine.ON_DEVICE)
        faults("tx_thermal=4")
        val ticker = YieldTicker(RunYield.Watch(RunKind.SWEEP)) { token }
        token.passIndex = 1
        assertNull("pass 1 starting is not a boundary", ticker.tick(context))
        repeat(3) { assertNull(ticker.tick(context)) }
        assertNull("the 5th tick reads the call only, not heat", ticker.tick(context))
        token.passIndex = 2
        assertEquals("a new pass: heat is read", YieldReason.HOT, ticker.tick(context))

        faults("tx_call_up=true")
        val calls = YieldTicker(RunYield.Watch(RunKind.TAP)) { token }
        repeat(4) { assertNull(calls.tick(context)) }
        assertEquals(YieldReason.CALL, calls.tick(context))
    }

    // ── Round 2 ──────────────────────────────────────────────────────────────────────────────

    private fun noticeClaimed() = com.baba.callvault.services.recording.SharedStatusNotice.claim(
        com.baba.callvault.services.recording.SharedStatusNotice.Owner.CARRIER,
        androidx.core.app.NotificationCompat.Builder(context, "test").build(),
    )

    @Test
    fun `the carrier service giving the notice back releases a call hold written after the call-end kick (M1)`() = runBlocking {
        val asked = mutableListOf<TranscriptionKick.Reason>()
        TranscriptionKick.install(context)
        TranscriptionKick.requester = { c, r, _ -> asked += r; runBlocking { TranscriptionKick.kick(c, r) } }
        // The late finish: the call-end kick ran, then the after-call run starts while our notice is still claimed.
        TranscriptionKick.kick(context, TranscriptionKick.Reason.CALL_END)
        noticeClaimed()
        assertEquals(ListenableWorker.Result.success(), afterCallWorker().doWork())
        assertEquals(HoldReason.CALL, held().single().holdReason)

        com.baba.callvault.services.recording.SharedStatusNotice.release(com.baba.callvault.services.recording.SharedStatusNotice.Owner.CARRIER)

        assertEquals(listOf(TranscriptionKick.Reason.CALL_END), asked)
        assertTrue("released by the notice, not left to the 15 min check", held().isEmpty())
        assertEquals(1, waiting(afterCallKey).size)
    }

    @Test
    fun `the app call's recording stopping posts the call-end kick (M1)`() {
        val src = java.io.File("src/main/java/com/baba/callvault/services/recording/VoipRecordingCoordinator.kt").readText()
        val body = blockOf(src, "private fun endRecording(")
        val stop = body.indexOf("recording = false")
        assertTrue(stop >= 0)
        assertTrue(Regex("""TranscriptionKick\.request\([^)]*Reason\.CALL_END""").containsMatchIn(body.substring(stop)))
        // A sample that must trip it.
        assertTrue(Regex("""TranscriptionKick\.request\([^)]*Reason\.CALL_END""").containsMatchIn("TranscriptionKick.request(context, TranscriptionKick.Reason.CALL_END)"))
    }

    private fun blockOf(src: String, signature: String): String {
        val start = src.indexOf(signature).also { check(it >= 0) { "$signature not found" } }
        val open = src.indexOf('{', start)
        var depth = 0
        for (i in open until src.length) {
            if (src[i] == '{') depth++
            if (src[i] == '}') { depth--; if (depth == 0) return src.substring(open, i + 1) }
        }
        error("unbalanced")
    }

    @Test
    fun `a call hold older than an hour on our own stuck notice is released, says so, and the notice is not trusted again (M3)`() {
        val now = 10L * 60 * 60 * 1000
        TranscriptionHolds.nowMs = { now }
        TranscriptionHolds.heldCheckEnqueue = { _, _ -> }
        noticeClaimed() // stuck: no call on the phone (telephony idle, mode NORMAL)
        TranscriptionParking.park(context, TranscriptionParking.Parked(name, null, false, null, afterCall = true, holdReason = HoldReason.CALL, heldAtMs = now - 61 * 60 * 1000))

        TranscriptionHolds.check(context)

        assertTrue(held().isEmpty())
        assertEquals(1, waiting(afterCallKey).size)
        assertTrue(QueueTestKit.timeline(context).contains("transcription hold released: call signal notice on for 1 h with no call on the phone"))
        assertNull("the stuck notice no longer holds a run", RunYield.Watch(RunKind.AFTER_CALL).reason(context))
    }

    @Test
    fun `a call hold older than an hour with a call on the phone is kept and told once an hour (M3)`() {
        var now = 10L * 60 * 60 * 1000
        TranscriptionHolds.nowMs = { now }
        TranscriptionHolds.heldCheckEnqueue = { _, _ -> }
        shadowOf(context.getSystemService(android.telephony.TelephonyManager::class.java)).setCallState(android.telephony.TelephonyManager.CALL_STATE_OFFHOOK)
        TranscriptionParking.park(context, TranscriptionParking.Parked(name, null, false, null, afterCall = true, holdReason = HoldReason.CALL, heldAtMs = now - 2 * 60 * 60 * 1000))
        fun told() = QueueTestKit.timeline(context).split("transcription still held: CALL for").size - 1
        val before = told()

        TranscriptionHolds.check(context)
        now += 15 * 60 * 1000
        TranscriptionHolds.check(context)

        assertEquals(HoldReason.CALL, held().single().holdReason)
        assertEquals("once an hour", before + 1, told())
        assertTrue(QueueTestKit.timeline(context).contains("transcription still held: CALL for 2 h (signals: telephony)"))
        now += 60 * 60 * 1000
        TranscriptionHolds.check(context)
        assertEquals(before + 2, told())
    }

    @Test
    fun `a cooled kick on a phone still hot keeps the heat hold (r1 L1, the E5 loop)`() = runBlocking {
        faults("tx_thermal=4")
        afterCallWorker().doWork()

        TranscriptionKick.kick(context, TranscriptionKick.Reason.COOLED)

        assertEquals(HoldReason.HOT, held().single().holdReason)
        assertTrue(parkedWork(afterCallKey).isEmpty())
    }

    @Test
    fun `a call hold that is now a Saver hold is held as one, with its charger request and no checks (r1 L2)`() = runBlocking {
        faults("tx_call_up=true")
        afterCallWorker().doWork()
        faults("tx_saver=on")

        TranscriptionHolds.check(context)

        assertEquals(HoldReason.SAVER, held().single().holdReason)
        assertTrue(waiting(afterCallKey).single().constraints.requiresCharging())
    }

    @Test
    fun `the app start queues a Saver hold's missing charger request (r1 L3)`() = runBlocking {
        faults("tx_saver=on")
        TranscriptionParking.park(context, TranscriptionParking.Parked(name, null, false, null, afterCall = true, holdReason = HoldReason.SAVER))
        assertTrue(parkedWork(afterCallKey).isEmpty())

        TranscriptionAppStart.run(context)

        assertTrue(waiting(afterCallKey).single().constraints.requiresCharging())
    }

    @Test
    fun `a hold made while the check runs always leaves a check queued (r1 L4)`() = runBlocking {
        val policies = mutableListOf<ExistingWorkPolicy>()
        TranscriptionHolds.heldCheckEnqueue = { _, policy -> policies += policy }
        faults("tx_call_up=true")

        TranscriptionHolds.heldCheckRunning = { true }
        afterCallWorker().doWork()
        TranscriptionHolds.heldCheckRunning = { false }
        afterCallWorker().doWork()

        assertEquals(listOf(ExistingWorkPolicy.APPEND_OR_REPLACE, ExistingWorkPolicy.KEEP), policies)
    }

    @Test
    fun `a held Drive-only tap keeps its Drive network rule when the hold is released (G10-F2 r1)`() = runBlocking {
        AppPreferences(context).setDriveWifiOnly(true)
        try {
        faults("tx_call_up=true")
        val driveTags = TranscriptionTags.tagsFor(TranscriptionTags.Request(TranscriptionTags.Kind.TAP, name, driveOnly = true)) + TranscriptionScheduler.TAG_RUN
        val worker = TestListenableWorkerBuilder<TranscriptionWorker>(context)
            .setInputData(workDataOf(TranscriptionWorker.KEY_DISPLAY_NAME to name, TranscriptionWorker.KEY_USER_REQUESTED to true))
            .setTags(driveTags.toList()).build()
        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        val record = held().single { it.key == tapKey }
        assertTrue("the held record lost the Drive rule", record.driveOnly)
        // The rebuild (a release) carries it as the tag and as the network rule.
        TranscriptionScheduler.enqueueParked(context, record)
        val info = parkedWork(tapKey).single { it.state == WorkInfo.State.ENQUEUED }
        assertTrue(TranscriptionTags.parse(info.tags).driveOnly)
        assertEquals(androidx.work.NetworkType.UNMETERED, info.constraints.requiredNetworkType)
        } finally {
            AppPreferences(context).setDriveWifiOnly(false)
        }
    }

    @Test
    fun `the pill's Stop deletes a held tap's checkpoint (r1 L7)`() = runBlocking {
        faults("tx_call_up=true")
        tapWorker().doWork()
        PassCheckpoint.open(context, name, "k", 1L)!!.write(PassCheckpoint.Pass(0, 0, 0, emptyList()))

        TranscriptionStops.stopWhatRuns(context)

        assertTrue(held().isEmpty())
        assertFalse(java.io.File(PassCheckpoint.root(context), PassCheckpoint.sha256(name)).exists())
    }

    @Test
    fun `a call hold older than an hour with no carrier signal but an app call active is kept (r2b)`() {
        val now = 10L * 60 * 60 * 1000
        TranscriptionHolds.nowMs = { now }
        TranscriptionHolds.heldCheckEnqueue = { _, _ -> }
        noticeClaimed() // our notice, no carrier signal, mode NORMAL
        com.baba.callvault.services.recording.VoipArmState.onArmed(1L) // the detector holds a WhatsApp call
        TranscriptionParking.park(context, TranscriptionParking.Parked(name, null, false, null, afterCall = true, holdReason = HoldReason.CALL, heldAtMs = now - 61 * 60 * 1000))
        assertEquals("the run would still yield", YieldReason.CALL, TranscriptionHolds.yieldsNow(context, RunKind.AFTER_CALL))
        assertEquals("the app call is seen", "appcall", StaleCallSignal.appCall(context))
        assertEquals("the hold is still there before the check", 1, held().size)

        TranscriptionHolds.check(context)

        assertEquals(HoldReason.CALL, held().single().holdReason)
        assertTrue(QueueTestKit.timeline(context).contains("transcription still held: CALL for 1 h (signals: appcall)"))
    }

    @Test
    fun `a call that ends before its hold is written still gets the call-end kick (r2b, M1 window)`() = runBlocking {
        val asked = mutableListOf<TranscriptionKick.Reason>()
        TranscriptionKick.requester = { _, r, _ -> asked += r }
        faults("tx_call_up=true")
        var reads = 0
        // The start read sees the call; the read right after the hold is written sees it over.
        TranscriptionHolds.yieldsNow = { _, _ -> reads++; null }
        afterCallWorker().doWork()

        assertEquals(listOf(TranscriptionKick.Reason.CALL_END), asked)
        assertEquals(1, reads)
    }
}
