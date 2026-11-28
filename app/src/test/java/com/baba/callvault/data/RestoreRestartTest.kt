/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.app.AlarmManager
import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.MainActivity
import com.baba.callvault.data.RestoreRestart.Readiness
import com.baba.callvault.data.RestoreRestart.Wait
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.services.recording.CallActivity
import com.baba.callvault.services.recording.CallActivity.AudioModeRead
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.ui.common.NewerDataGate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * G17-C r3 item 4: "Restart now" after a staged restore. The tap is refused unless the phone is idle (each gate below), and when it
 * is allowed it sets the relaunch of MainActivity BEFORE it ends the process. The next process's first read then carries out the
 * staged restore, byte for byte, before anything opens the database.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RestoreRestartTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    @get:Rule
    val isolatedWork = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dir: File get() = context.getDatabasePath("recordings.db").parentFile!!
    private val base = "recordings.db.newer-v${RecordingDatabase.SCHEMA_VERSION}-20261101-101010"
    private val alarms get() = shadowOf(context.getSystemService(AlarmManager::class.java))

    @After
    fun tearDown() = RestoreRestart.resetForTest()

    private val noCall = CallActivity.CallSignals(
        recordingNotice = false, voipRecording = false, audioMode = AudioModeRead.NORMAL,
        managedCall = false, telecomInCall = false, telephonyNotIdle = false, voipRing = false,
    )

    private fun idle(staged: Boolean = true) =
        RestoreRestart.Inputs(staged = staged, call = noCall, recordingHere = false, stagingLive = false, recorderWork = emptySet())

    private fun waits(inputs: RestoreRestart.Inputs): Wait? = (RestoreRestart.decide(inputs) as? Readiness.Waiting)?.why

    // ---- each gate ----

    @Test
    fun `idle with a staged restore is ready`() {
        assertEquals(Readiness.Ready, RestoreRestart.decide(idle()))
    }

    @Test
    fun `nothing staged means nothing to restart for`() {
        assertEquals(Wait.NOTHING_STAGED, waits(idle(staged = false)))
    }

    @Test
    fun `every call signal that says yes makes it wait for the call`() {
        val yes = listOf(
            noCall.copy(recordingNotice = true), noCall.copy(voipRecording = true), noCall.copy(managedCall = true),
            noCall.copy(telecomInCall = true), noCall.copy(telephonyNotIdle = true), noCall.copy(voipRing = true),
            noCall.copy(audioMode = AudioModeRead.NOT_NORMAL),
        )
        yes.forEach { signals -> assertEquals("$signals", Wait.CALL, waits(idle().copy(call = signals))) }
    }

    @Test
    fun `a call signal that cannot be read is never read as no call`() {
        val unread = listOf(
            noCall.copy(managedCall = null), noCall.copy(telecomInCall = null), noCall.copy(telephonyNotIdle = null),
            noCall.copy(audioMode = AudioModeRead.UNREAD),
        )
        unread.forEach { signals -> assertEquals("$signals", Wait.CANT_CHECK, waits(idle().copy(call = signals))) }
        assertEquals("a known call beats an unread signal", Wait.CALL, waits(idle().copy(call = noCall.copy(telecomInCall = null, telephonyNotIdle = true))))
    }

    @Test
    fun `a recording, a live staging file or a running recorder-kind worker makes it wait`() {
        assertEquals(Wait.RECORDING, waits(idle().copy(recordingHere = true)))
        assertEquals(Wait.RECORDING, waits(idle().copy(stagingLive = true)))
        RestoreRestart.RECORDER_WORKERS.forEach { worker -> assertEquals(worker, Wait.RECORDING, waits(idle().copy(recorderWork = setOf(worker)))) }
    }

    @Test
    fun `no answer from WorkManager is not none running`() {
        assertEquals(Wait.CANT_CHECK, waits(idle().copy(recorderWork = null)))
    }

    @Test
    fun `the publishers, the rescue, the after-call steps and the Drive copy are the recorder kind`() {
        val expected = setOf(
            "CutOffRescueWorker", "WaitingRecordingsWorker", "FolderWatchWorker", "CutOffRepairWorker",
            "AfterCallDeleteWorker", "AfterCallKeepWorker", "AfterCallUnansweredWorker", "OwnPublishDrainWorker", "RecordingCopyWorker",
            "TranscriptionWorker", "SummaryWorker",
        )
        assertEquals(expected, RestoreRestart.RECORDER_WORKERS)
    }

    @Test
    fun `the real WorkManager query answers, with no recorder work running`() {
        isolatedWork.start()
        assertEquals(emptySet<String>(), RestoreRestart.runningRecorderWork(context))
    }

    @Test
    fun `every reason to wait has its own words, and nothing staged any more says nothing`() {
        val words = Wait.entries.associateWith { com.baba.callvault.ui.screens.restartWaitText(it) }
        assertEquals(null, words[Wait.NOTHING_STAGED])
        val shown = words.filterKeys { it != Wait.NOTHING_STAGED }.values
        assertTrue(shown.all { it != null })
        assertEquals("distinct words", shown.size, shown.toSet().size)
        assertEquals(context.getString(com.baba.callvault.R.string.aside_restart_wait_call), "Finish the call first.")
    }

    // ---- the tap ----

    @Test
    fun `when not idle the tap ends nothing and sets no relaunch`() {
        var ended = 0
        RestoreRestart.handoffOverride = { ended++ }
        RestoreRestart.inputsOverride = { idle().copy(call = noCall.copy(telephonyNotIdle = true)) }

        assertEquals(Readiness.Waiting(Wait.CALL), RestoreRestart.restart(context))

        assertEquals(0, ended)
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test
    fun `when idle the relaunch of MainActivity is set first, then the process ends`() {
        val alarmsWhenEnded = mutableListOf<Int>()
        RestoreRestart.handoffOverride = { alarmsWhenEnded += alarms.scheduledAlarms.size }
        RestoreRestart.inputsOverride = { idle() }
        val now = SystemClock.elapsedRealtime()

        assertEquals(Readiness.Ready, RestoreRestart.restart(context))

        assertEquals("ended once, with the relaunch already set", listOf(1), alarmsWhenEnded)
        val alarm = alarms.scheduledAlarms.single()
        assertEquals(MainActivity::class.java.name, shadowOf(alarm.operation).savedIntent.component?.className)
        assertTrue(shadowOf(alarm.operation).isActivity)
        val delay = alarm.triggerAtTime - now
        assertTrue("1-2 s out: $delay", delay in 1_000L..2_000L)
    }

    @Test
    fun `a running transcription or summary worker is not idle`() {
        listOf("TranscriptionWorker", "SummaryWorker").forEach { worker ->
            assertEquals(worker, Wait.RECORDING, waits(idle().copy(recorderWork = setOf(worker))))
        }
    }

    @Test
    fun `the tap hands over to the restart activity of the other process, after the relaunch alarm is set`() {
        RestoreRestart.inputsOverride = { idle() }

        assertEquals(Readiness.Ready, RestoreRestart.restart(context))

        assertEquals("the backup alarm is set", 1, alarms.scheduledAlarms.size)
        val started = shadowOf(context as android.app.Application).nextStartedActivity
        assertEquals(RestartActivity::class.java.name, started.component?.className)
        assertEquals(android.os.Process.myPid(), started.getIntExtra(RestartHandoff.EXTRA_OLD_PID, -1))
        assertTrue(started.flags and android.content.Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test
    fun `when the restart activity cannot be started nothing ends and the backup alarm is taken back`() {
        RestoreRestart.inputsOverride = { idle() }
        RestoreRestart.handoffOverride = { error("no activity") }

        assertEquals(Readiness.Waiting(Wait.NOT_SCHEDULED), RestoreRestart.restart(context))

        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    // ---- the :restart process ----

    private fun proc(pid: Int, uid: Int, name: String, vararg pkgs: String) = RestartHandoff.Proc(pid, uid, name, pkgs.toList())
    private val me = context.packageName

    @Test
    fun `only a main process of this package and uid may be ended`() {
        val running = listOf(
            proc(100, 10_001, me, me),
            proc(101, 10_001, "$me:drive", me),
            proc(102, 10_001, "$me:restart", me),
            proc(103, 10_002, "other.app", "other.app"),
            proc(104, 10_002, me, me),
            proc(105, 10_001, me, "other.app"),
        )
        fun ok(pid: Int, own: Int = 102) = RestartHandoff.mayEnd(pid, own, 10_001, me, running)
        assertTrue(ok(100))
        assertFalse("the copier process", ok(101))
        assertFalse("itself", ok(102))
        assertFalse("another app", ok(103))
        assertFalse("same name, another uid", ok(104))
        assertFalse("not our package in the list", ok(105))
        assertFalse("unknown pid", ok(999))
        assertFalse("no pid", ok(-1))
        assertFalse("pid 0", ok(0))
        assertFalse("no process list", RestartHandoff.mayEnd(100, 102, 10_001, me, null))
    }

    @Test
    fun `the restart activity starts MainActivity first, then ends the old process, and only if it is ours`() {
        val order = mutableListOf<String>()
        val running = listOf(proc(100, 10_001, me, me))
        val intent = RestartHandoff.handoffIntent(context, 100)
        RestartHandoff.run(intent, 102, 10_001, me, { running }, { order += "start:${it.component?.className}" }, { order += "cancel" }, { order += "end:$it" })
        assertEquals(listOf("start:${MainActivity::class.java.name}", "cancel", "end:100"), order)

        order.clear()
        val foreign = RestartHandoff.handoffIntent(context, 103)
        RestartHandoff.run(foreign, 102, 10_001, me, { running }, { order += "start" }, { order += "cancel" }, { order += "end:$it" })
        assertEquals("MainActivity still opens, nothing foreign is ended", listOf("start", "cancel"), order)

        order.clear()
        RestartHandoff.run(intent, 102, 10_001, me, { running }, { error("blocked") }, { order += "cancel" }, { order += "end:$it" })
        assertEquals("a start that failed ends nothing", emptyList<String>(), order)
    }

    @Test
    fun `after a successful handoff the backup alarm is cancelled before the kill, and after a failed start it stays set`() {
        val running = listOf(proc(100, 10_001, me, me))
        val intent = RestartHandoff.handoffIntent(context, 100)

        RestoreRestart.scheduleRelaunch(context)
        assertEquals(1, alarms.scheduledAlarms.size)
        var alarmsAtKill = -1
        RestartHandoff.run(intent, 102, 10_001, me, { running }, { }, { RestoreRestart.cancelRelaunch(context) }, { alarmsAtKill = alarms.scheduledAlarms.size })
        assertEquals("cancelled before the kill", 0, alarmsAtKill)

        RestoreRestart.scheduleRelaunch(context)
        alarmsAtKill = -1
        RestartHandoff.run(intent, 102, 10_001, me, { running }, { error("blocked") }, { RestoreRestart.cancelRelaunch(context) }, { alarmsAtKill = -2 })
        assertEquals("a failed start leaves the alarm set", 1, alarms.scheduledAlarms.size)
        assertEquals("and nothing was ended", -1, alarmsAtKill)
    }

    @Test
    fun `the restart activity is declared for the restart process only, and kept out of recents`() {
        val info = context.packageManager.getActivityInfo(
            android.content.ComponentName(context, RestartActivity::class.java), 0,
        )
        assertEquals("$me:restart", info.processName)
        assertFalse(info.exported)
        assertTrue(info.flags and android.content.pm.ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS != 0)
    }

    @Test
    fun `the restart process starts nothing of the app`() {
        assertTrue(RestartHandoff.isRestartProcess("$me:restart"))
        assertFalse(RestartHandoff.isRestartProcess(me))
        assertFalse(RestartHandoff.isRestartProcess("$me:drive"))
        assertFalse(RestartHandoff.isRestartProcess(null))
        val source = java.io.File("src/main/java/com/baba/callvault/CallVaultApplication.kt").readText()
        val body = source.substring(source.indexOf("override fun onCreate()"))
        val guard = body.indexOf("RestartHandoff.isRestartProcess")
        val firstInit = Regex("""AppLogger\.init|isCopierProcess|ProcessScope|NumberDataWarmup|AppStartRing|\.attach\(""").find(body)!!.range.first
        assertTrue("the :restart guard exists", guard >= 0)
        assertTrue("and comes before any start-up work", guard < firstInit)
        assertTrue("and returns", body.substring(guard, firstInit).contains("return"))
    }

    // ---- staged, then the tap, then the next process ----

    @Test
    fun `a staged restore is carried out by the process the tap starts, byte for byte`() = runBlocking {
        val set = asideSet()
        RecordingDatabase.build(context, "recordings.db").apply { recordingDao().count(); close() }
        RecordingDatabase.get(context).recordingDao().count() // Room is open: the restore is staged
        val offer = DataRestore.offers(context).single { it.base == base }
        assertEquals(DataRestore.Outcome.Staged, DataRestore.restore(context, offer, setCurrentAsideFirst = true))
        assertEquals(setOf(SchemaGuard.Db.RECORDINGS), DataRestore.staged(context))
        val gate = NewerDataGate.read(context)
        assertTrue("the card shows the staged restore: $gate", gate is NewerDataGate.State.Offer && gate.staged == setOf(SchemaGuard.Db.RECORDINGS))

        var ended = false
        RestoreRestart.handoffOverride = { ended = true }
        // The call and work reads are the device's; here they are idle, and the staged flag is the real one.
        RestoreRestart.inputsOverride = { idle(staged = DataRestore.staged(it).isNotEmpty()) }
        assertEquals(Readiness.Ready, RestoreRestart.restart(context))
        assertTrue(ended)

        IsolatedDbRule.newProcess()
        assertEquals(SchemaGuard.Verdict.Ok, SchemaGuard.verdict(context, SchemaGuard.Db.RECORDINGS))
        assertEquals("brought back before anything opened it", set, File(dir, "recordings.db").readBytes().toList())
        assertEquals(emptySet<SchemaGuard.Db>(), DataRestore.staged(context))
        assertFalse(dir.list().orEmpty().any { it.endsWith(AsideFiles.REQUEST_SUFFIX) })
        assertEquals(1, RecordingDatabase.get(context).recordingDao().count())
    }

    private fun asideSet(): List<Byte> = runBlocking {
        val db = RecordingDatabase.build(context, "staging.db")
        db.recordingDao().upsert(RecordingEntry("a.ogg", localUri = "content://dev/a", lastModified = 1L, origin = RecordingOrigin.RECORDED))
        db.close()
        assertTrue(File(dir, "staging.db").renameTo(File(dir, base)))
        File(dir, base).readBytes().toList()
    }
}
