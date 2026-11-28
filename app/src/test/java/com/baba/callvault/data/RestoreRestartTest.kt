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
        RestoreRestart.endProcessOverride = { ended++ }
        RestoreRestart.inputsOverride = { idle().copy(call = noCall.copy(telephonyNotIdle = true)) }

        assertEquals(Readiness.Waiting(Wait.CALL), RestoreRestart.restart(context))

        assertEquals(0, ended)
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test
    fun `when idle the relaunch of MainActivity is set first, then the process ends`() {
        val alarmsWhenEnded = mutableListOf<Int>()
        RestoreRestart.endProcessOverride = { alarmsWhenEnded += alarms.scheduledAlarms.size }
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
        RestoreRestart.endProcessOverride = { ended = true }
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
