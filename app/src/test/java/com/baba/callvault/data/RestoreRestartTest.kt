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
import org.junit.Before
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

    @Before
    fun processList() {
        org.robolectric.shadows.ShadowProcess.setPid(4321)
        RestoreRestart.processesOverride = { listOf(RestartHandoff.Proc(4321, android.os.Process.myUid(), context.packageName, listOf(context.packageName))) }
    }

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


    /** A process list that still shows [pid] for [alive] reads, then no longer. */
    private fun listThatEmptiesAfter(alive: Int, pid: Int): () -> List<RestartHandoff.Proc> {
        var reads = 0
        return { if (reads++ < alive) listOf(proc(pid, 10_001, me, me)) else emptyList() }
    }

    @Test
    fun `the restart activity ends the old process first, waits until it is gone, and only then starts MainActivity`() {
        val order = mutableListOf<String>()
        var ended = false
        val reads = listThatEmptiesAfter(alive = 3, pid = 100)
        val running = { reads().also { order += if (it.isEmpty()) "gone" else "alive" } }
        val intent = RestartHandoff.handoffIntent(context, 100)

        val outcome = RestartHandoff.run(
            intent, 102, 10_001, me, running,
            end = { order += "end:$it"; ended = true },
            pause = { order += "wait" },
            startMain = { assertTrue(ended); order += "start:${it.component?.className}" },
        )

        assertEquals(RestartHandoff.Outcome.STARTED, outcome)
        assertEquals("end:100", order[1].takeIf { it.startsWith("end") } ?: order.first { it.startsWith("end") })
        assertTrue("the kill comes before every wait", order.indexOf("end:100") < order.indexOf("wait"))
        assertTrue("the wait comes before the start", order.lastIndexOf("wait") < order.indexOfFirst { it.startsWith("start") })
        assertEquals("start:${MainActivity::class.java.name}", order.last())
    }

    @Test
    fun `MainActivity is not started while the old process is still alive, and the alarm is left to cover it`() {
        val order = mutableListOf<String>()
        RestoreRestart.scheduleRelaunch(context)
        val alive = { listOf(proc(100, 10_001, me, me)) }

        val outcome = RestartHandoff.run(
            RestartHandoff.handoffIntent(context, 100), 102, 10_001, me, alive,
            end = { order += "end" }, pause = { order += "wait" }, startMain = { order += "start" },
        )

        assertEquals(RestartHandoff.Outcome.STILL_ALIVE, outcome)
        assertFalse("never started", "start" in order)
        assertEquals("a bounded wait", RestartHandoff.WAIT_STEPS, order.count { it == "wait" })
        assertEquals("the restart activity does not touch the alarm", 1, alarms.scheduledAlarms.size)
    }

    @Test
    fun `a pid that is not ours is neither ended nor followed by a start`() {
        val order = mutableListOf<String>()
        val running = listOf(proc(100, 10_001, me, me))
        val outcome = RestartHandoff.run(
            RestartHandoff.handoffIntent(context, 103), 102, 10_001, me, { running },
            end = { order += "end" }, pause = { order += "wait" }, startMain = { order += "start" },
        )
        assertEquals(RestartHandoff.Outcome.NOT_OURS, outcome)
        assertEquals(emptyList<String>(), order)
    }

    @Test
    fun `a start that failed is told, and the alarm stays`() {
        RestoreRestart.scheduleRelaunch(context)
        val outcome = RestartHandoff.run(
            RestartHandoff.handoffIntent(context, 100), 102, 10_001, me, listThatEmptiesAfter(alive = 1, pid = 100),
            end = { }, pause = { }, startMain = { error("blocked") },
        )
        assertEquals(RestartHandoff.Outcome.START_FAILED, outcome)
        assertEquals(1, alarms.scheduledAlarms.size)
    }

    @Test
    fun `only MainActivity arriving by the hand-over takes the backup alarm back, and a relaunch that does fire only brings the task forward`() {
        RestoreRestart.scheduleRelaunch(context)
        assertEquals(1, alarms.scheduledAlarms.size)
        RestoreRestart.onArrival(context, null)
        RestoreRestart.onArrival(context, RestartHandoff.VIA_ALARM)
        assertEquals("a start with no proof (the keep-alive restart, a launcher start) leaves it armed", 1, alarms.scheduledAlarms.size)
        RestoreRestart.onArrival(context, RestartHandoff.VIA_HANDOFF)
        assertEquals(0, alarms.scheduledAlarms.size)
        RestoreRestart.onArrival(context, RestartHandoff.VIA_HANDOFF)

        RestoreRestart.scheduleRelaunch(context)
        val flags = shadowOf(alarms.scheduledAlarms.single().operation).savedIntent.flags
        assertTrue(flags and android.content.Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertEquals("no CLEAR_TASK: a late alarm must not rebuild the app", 0, flags and android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
    }

    @Test
    fun `when this process cannot be ended by the hand-over the tap says not done, sets nothing, and tells it`() {
        var handedOver = false
        RestoreRestart.inputsOverride = { idle() }
        RestoreRestart.processesOverride = { emptyList() }
        RestoreRestart.handoffOverride = { handedOver = true }

        assertEquals(Readiness.Waiting(Wait.NOT_SCHEDULED), RestoreRestart.restart(context))

        assertFalse(handedOver)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        val said = com.baba.callvault.utils.safelog.SafeLine.of(
            com.baba.callvault.utils.safelog.templates.LibraryLines.SCHEMA_RESTART_CANNOT_END,
        ).render()
        assertTrue(said, said.contains("cannot be ended"))
    }

    @Test
    fun `the hand-over start and the backup alarm each carry their route`() {
        val running = listOf(proc(100, 10_001, me, me))
        var started: android.content.Intent? = null
        val reads = listThatEmptiesAfter(1, 100)
        RestartHandoff.run(RestartHandoff.handoffIntent(context, 100), 102, 10_001, me, reads, end = { }, pause = { }, startMain = { started = it })
        assertEquals("HANDOFF", started!!.getStringExtra(RestartHandoff.EXTRA_VIA))

        RestoreRestart.scheduleRelaunch(context)
        val alarmIntent = shadowOf(alarms.scheduledAlarms.single().operation).savedIntent
        assertEquals("ALARM", alarmIntent.getStringExtra(RestartHandoff.EXTRA_VIA))
        assertTrue(running.isNotEmpty())
    }

    private fun arrival(via: String?): List<String> {
        val said = mutableListOf<String>()
        RestoreRestart.lineSink = { said += it.render() }
        RestoreRestart.recordArrival(context, via)
        return said
    }

    @Test
    fun `a new process that came by the hand-over says so once, with whether a staged restore is left`() {
        val said = arrival("HANDOFF")
        assertEquals(1, said.size)
        assertTrue(said.single(), said.single().contains("arrived by HANDOFF") && said.single().contains("staged restore left false"))
    }

    @Test
    fun `a process that came by the backup alarm says the hand-over did not complete, with the word the restart process left`() {
        RestartHandoff.writeOutcome(context, RestartHandoff.Outcome.STILL_ALIVE)
        val said = arrival("ALARM")
        assertEquals(1, said.size)
        assertTrue(said.single(), said.single().contains("arrived by ALARM") && said.single().contains("did not complete") && said.single().contains("STILL_ALIVE"))
        assertEquals("the marker is read once", null, RestartHandoff.takeOutcome(context))
    }

    @Test
    fun `the alarm route with no marker says the cause is unknown, and an ordinary start says nothing`() {
        val said = arrival("ALARM")
        assertTrue(said.single(), said.single().contains("did not complete") && said.single().contains("UNKNOWN"))
        assertEquals(emptyList<String>(), arrival(null))
        assertEquals(emptyList<String>(), arrival("garbage"))
    }

    @Test
    fun `the outcome marker holds one enum word, and a damaged one reads as nothing`() {
        RestartHandoff.writeOutcome(context, RestartHandoff.Outcome.START_FAILED)
        assertEquals(RestartHandoff.Outcome.START_FAILED, RestartHandoff.takeOutcome(context))
        java.io.File(context.noBackupFilesDir, RestartHandoff.MARKER_FILE).writeText("rm -rf /\n")
        assertEquals(null, RestartHandoff.takeOutcome(context))
        assertFalse(java.io.File(context.noBackupFilesDir, RestartHandoff.MARKER_FILE).exists())
    }

    @Test
    fun `a marker older than two minutes is ignored and deleted, and a stale one never makes a restart line`() {
        RestartHandoff.writeOutcome(context, RestartHandoff.Outcome.STILL_ALIVE)
        val later = System.currentTimeMillis() + RestartHandoff.MARKER_MAX_AGE_MS + 1_000
        assertEquals(null, RestartHandoff.takeOutcome(context, later))
        assertFalse(java.io.File(context.noBackupFilesDir, RestartHandoff.MARKER_FILE).exists())

        RestartHandoff.writeOutcome(context, RestartHandoff.Outcome.STILL_ALIVE)
        val said = arrival("ALARM")
        assertTrue(said.single(), said.single().contains("STILL_ALIVE"))

        java.io.File(context.noBackupFilesDir, RestartHandoff.MARKER_FILE).writeText("STILL_ALIVE:1")
        assertTrue("an old stamp reads as UNKNOWN", arrival("ALARM").single().contains("UNKNOWN"))
        assertEquals("an ordinary launch logs nothing", emptyList<String>(), arrival(null))
    }

    @Test
    fun `the hand-over start and the arrival record are wired in MainActivity`() {
        val main = java.io.File("src/main/java/com/baba/callvault/MainActivity.kt").readText()
        assertEquals("first creation and a new intent", 2, Regex("""RestoreRestart\.noteArrival\(""").findAll(main).count())
    }

    @Test
    fun `the hand-over names MainActivity by a string that is the real class`() {
        assertEquals(MainActivity::class.java.name, RestartHandoff.MAIN_ACTIVITY)
    }

    @Test
    fun `the application start never cancels the backup alarm, so a keep-alive restart cannot disarm it`() {
        val source = java.io.File("src/main/java/com/baba/callvault/CallVaultApplication.kt").readText()
        assertFalse(source.contains("atProcessStart"))
        assertFalse(source.contains("cancelRelaunch"))
    }

    @Test
    fun `the arrival is noted once, and the route is taken out of the intent`() {
        val intent = android.content.Intent().putExtra(RestartHandoff.EXTRA_VIA, RestartHandoff.VIA_HANDOFF)
            .putExtra(RestartHandoff.EXTRA_AT, android.os.SystemClock.elapsedRealtime())
        RestoreRestart.noteArrival(context, intent)
        assertFalse("consumed, so a recents relaunch or onNewIntent does not log it again", intent.hasExtra(RestartHandoff.EXTRA_VIA))
        assertFalse("and its stamp with it", intent.hasExtra(RestartHandoff.EXTRA_AT))
    }

    @Test
    fun `the route is a one-shot token that expires, so a recents relaunch of an old task root says nothing`() {
        val now = 10_000_000L
        fun route(via: String?, at: Long?) = android.content.Intent().apply {
            via?.let { putExtra(RestartHandoff.EXTRA_VIA, it) }
            at?.let { putExtra(RestartHandoff.EXTRA_AT, it) }
        }
        assertEquals("HANDOFF", RestartHandoff.freshVia(route("HANDOFF", now - 1_000), now))
        assertEquals("ALARM", RestartHandoff.freshVia(route("ALARM", now - RestartHandoff.MARKER_MAX_AGE_MS), now))
        assertEquals("older than two minutes", null, RestartHandoff.freshVia(route("HANDOFF", now - RestartHandoff.MARKER_MAX_AGE_MS - 1), now))
        assertEquals("no stamp", null, RestartHandoff.freshVia(route("HANDOFF", null), now))
        assertEquals("no route", null, RestartHandoff.freshVia(route(null, now), now))
        assertEquals("no intent", null, RestartHandoff.freshVia(null, now))
        assertEquals("a stamp from after a reboot clock reset (in the future)", null, RestartHandoff.freshVia(route("HANDOFF", now + 1), now))
    }

    @Test
    fun `both routes are stamped when they start`() {
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(5))
        var started: android.content.Intent? = null
        RestartHandoff.run(RestartHandoff.handoffIntent(context, 100), 102, 10_001, me, listThatEmptiesAfter(1, 100), end = { }, pause = { }, startMain = { started = it })
        assertTrue(started!!.getLongExtra(RestartHandoff.EXTRA_AT, 0L) > 0L)
        RestoreRestart.scheduleRelaunch(context)
        assertTrue(shadowOf(alarms.scheduledAlarms.single().operation).savedIntent.getLongExtra(RestartHandoff.EXTRA_AT, 0L) > 0L)
    }

    @Test
    fun `an expired route leaves one stale line instead of silence, and an unknown word leaves none`() {
        val said = mutableListOf<String>()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(10))
        RestoreRestart.lineSink = { said += it.render() }
        val stale = android.content.Intent().putExtra(RestartHandoff.EXTRA_VIA, RestartHandoff.VIA_ALARM).putExtra(RestartHandoff.EXTRA_AT, 1L)
        assertEquals(RestartHandoff.VIA_ALARM, RestartHandoff.routeOf(stale))
        assertEquals(null, RestartHandoff.routeOf(android.content.Intent().putExtra(RestartHandoff.EXTRA_VIA, "garbage")))

        RestoreRestart.recordStaleRoute(context, RestartHandoff.VIA_ALARM)

        assertEquals(1, said.size)
        assertTrue(said.single(), said.single().contains("ignored") && said.single().contains("expired"))
    }

    @Test
    fun `noteArrival with an expired route tells the stale line off the main thread`() {
        val said = java.util.concurrent.CopyOnWriteArrayList<String>()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(10))
        RestoreRestart.lineSink = { said += it.render() }
        val stale = android.content.Intent().putExtra(RestartHandoff.EXTRA_VIA, RestartHandoff.VIA_HANDOFF).putExtra(RestartHandoff.EXTRA_AT, 1L)

        RestoreRestart.noteArrival(context, stale)

        repeat(100) { if (said.isEmpty()) Thread.sleep(20) }
        assertEquals(1, said.size)
        assertTrue(said.single(), said.single().contains("expired"))
        assertFalse("and it is not said as an arrival", said.single().contains("arrived"))
    }

    private fun markerFile() = java.io.File(context.noBackupFilesDir, RestartHandoff.MARKER_FILE)

    @Test
    fun `a restart activity that is re-created begins no second hand-over`() {
        markerFile().delete()
        val intent = RestartHandoff.handoffIntent(context, 99_999)

        // First creation: a pid that is not ours is refused and the marker says so.
        org.robolectric.Robolectric.buildActivity(RestartActivity::class.java, intent).create().get()
        assertTrue("the first creation ran begin()", markerFile().exists())
        markerFile().delete()

        // Re-creation with saved state: nothing begins, the activity just finishes.
        val again = org.robolectric.Robolectric.buildActivity(RestartActivity::class.java, intent).create(android.os.Bundle()).get()
        assertFalse("no second begin()", markerFile().exists())
        assertTrue(again.isFinishing)
    }

    @Test
    fun `the restart process waits without blocking its main thread`() {
        val code = java.io.File("src/main/java/com/baba/callvault/data/RestartActivity.kt").readText()
        val thread = code.indexOf("Handler(Looper.getMainLooper())")
        assertTrue("the wait is a main-thread Handler poll", thread >= 0 && code.contains("postDelayed"))
        assertFalse("never a blocking sleep or a hand-made thread", Regex("""Thread\s*\.\s*sleep|Thread\s*\{|CoroutineScope\(""").containsMatchIn(code))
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
