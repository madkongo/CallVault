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
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.QueueTestKit.Outcome
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10-B r2 H1 (the battery loop): a kick restarts a request only when its trigger resolved the CAUSE of its last deferral,
 * and a run never kicks itself. The requests defer INSIDE the gate, so their own leave fires the real kick hook.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KickCauseTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val script = QueueTestKit.Script()
    private val asked = mutableListOf<Pair<TranscriptionKick.Reason, UUID?>>()

    @Before
    fun setUp() {
        QueueTestKit.reset(context)
        QueueTestKit.startWorkManager(workManagerRule, script)
        TranscriptionKick.install(context)
        TranscriptionKick.requester = { _, reason, self -> asked += reason to self }
        script.insideGate = true
    }

    @After
    fun tearDown() = QueueTestKit.reset(context)

    /** One tap that deferred inside the gate for [cause]; its own leave asked for a kick. */
    private fun deferredTap(cause: TranscriptionDeferrals.Cause): UUID {
        script.cause = cause
        script.next = { Outcome.DEFER }
        TranscriptionScheduler.runNow(context, "A.ogg", userRequested = true)
        val id = QueueTestKit.tapInfos(context, "A.ogg").single().id
        assertEquals(cause, TranscriptionDeferrals.lastCause(context, id))
        script.next = { Outcome.SUCCESS }
        return id
    }

    /** Runs every kick asked for so far, as the kick job would. */
    private fun runAskedKicks(): Int = asked.toList().also { asked.clear() }
        .sumOf { (reason, self) -> runBlocking { TranscriptionKick.kick(context, reason, self) } }

    /** Another run passes through the gate: its leave asks for a GATE_LEAVE kick. */
    private fun anotherRunLeaves() {
        val other = UUID.randomUUID()
        TranscriptionRunGate.tryEnter(TranscriptionRunGate.Kind.SWEEP, other)
        TranscriptionRunGate.leave(TranscriptionRunGate.Kind.SWEEP, other)
    }

    @Test
    fun `twenty gate leaves with the catalog unreadable re-run nothing before the back-off`() {
        val id = deferredTap(TranscriptionDeferrals.Cause.CATALOG_UNREAD)
        RenameForwarding.catalogContains = { _, _ -> null }
        val runs = script.runs.size

        repeat(20) { anotherRunLeaves() }
        assertEquals("no kick was asked for", 21, asked.size)
        assertEquals(0, runAskedKicks())

        assertEquals("the request was replaced", id, QueueTestKit.tapInfos(context, "A.ogg").single().id)
        assertEquals("it ran again before its back-off", runs, script.runs.size)
    }

    @Test
    fun `a run never kicks itself, even when its cause reads fine now`() {
        val id = deferredTap(TranscriptionDeferrals.Cause.CATALOG_UNREAD)
        // Only its own leave asked for a kick.
        assertEquals(listOf(TranscriptionKick.Reason.GATE_LEAVE to id), asked)

        assertEquals(0, runAskedKicks())

        assertEquals(id, QueueTestKit.tapInfos(context, "A.ogg").single().id)
    }

    @Test
    fun `an unreadable catalog that reads again is kicked by the next trigger`() {
        val id = deferredTap(TranscriptionDeferrals.Cause.CATALOG_UNREAD)
        asked.clear()
        anotherRunLeaves()

        assertEquals(1, runAskedKicks())

        assertNotEquals(id, QueueTestKit.tapInfos(context, "A.ogg").single().id)
    }

    @Test
    fun `a missing model is kicked once by the model download finishing, never by a gate leave`() {
        val id = deferredTap(TranscriptionDeferrals.Cause.MODEL_MISSING)
        repeat(5) { anotherRunLeaves() }
        assertEquals(0, runAskedKicks())
        assertEquals(id, QueueTestKit.tapInfos(context, "A.ogg").single().id)

        assertEquals(1, runBlocking { TranscriptionKick.kick(context, TranscriptionKick.Reason.MODEL_READY) })
        assertEquals(0, runBlocking { TranscriptionKick.kick(context, TranscriptionKick.Reason.MODEL_READY) })

        assertNotEquals(id, QueueTestKit.tapInfos(context, "A.ogg").single().id)
        assertEquals("it ran more than once after the model arrived", 2, script.runs.size)
    }

    @Test
    fun `a busy deferral is kicked by a gate leave`() {
        val busy = deferredTap(TranscriptionDeferrals.Cause.BUSY)
        asked.clear()
        anotherRunLeaves()
        assertEquals(1, runAskedKicks())
        assertNotEquals(busy, QueueTestKit.tapInfos(context, "A.ogg").single().id)
    }

    @Test
    fun `the real worker holds a missing model and records no deferral`() = runBlocking {
        val worker = TestListenableWorkerBuilder<TranscriptionWorker>(context)
            .setInputData(workDataOf(TranscriptionWorker.KEY_DISPLAY_NAME to "A.ogg", TranscriptionWorker.KEY_USER_REQUESTED to true))
            .build()

        // No model in a JVM test: the on-device service holds the run for it (BabApps #576), it no longer retries.
        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        assertEquals(null, TranscriptionDeferrals.lastCause(context, worker.id))
        assertEquals(TranscriptionParking.HoldReason.MODEL, TranscriptionParking.all(context).single().holdReason)
    }
}
