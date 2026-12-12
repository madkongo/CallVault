/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.summary

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import com.baba.callvault.summary.SummaryTestKit.Outcome
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.HeavyModelPermit
import com.baba.callvault.transcription.RunEngine
import com.baba.callvault.transcription.RunKind
import com.baba.callvault.transcription.RunToken
import com.baba.callvault.transcription.TranscriptionAppStart
import com.baba.callvault.transcription.TranscriptionDeferrals
import com.baba.callvault.transcription.TranscriptionKick
import com.baba.callvault.transcription.TranscriptionWorkList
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
 * The summary rows of G10 §11 `KickGuardTest`, `KickTest` and `DeferralPruneTest` (§3.7, §3.9, §6.1, N2-133, r3 R3-1): a
 * summary waiting on the permit is kicked when it is released, through the real release hook, with its back-off reset; a
 * summary with a real failure is not; and its deferral count survives the app-start prune, so it is kicked after a restart.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SummaryKickTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val script = SummaryTestKit.Script()
    private val reasons = mutableListOf<TranscriptionKick.Reason>()
    private val prefs get() = context.getSharedPreferences("cv_transcription_deferrals", Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        SummaryTestKit.reset(context)
        SummaryTestKit.startWorkManager(workManagerRule, script)
        TranscriptionKick.install(context)
        TranscriptionKick.requester = { _, reason, _ -> reasons += reason }
    }

    @After
    fun tearDown() = SummaryTestKit.reset(context)

    private fun only(name: String) = SummaryTestKit.infos(context, name).single()

    @Test
    fun `a summary with only permit deferrals is kicked on the permit's release, its back-off reset`() {
        script.next = { Outcome.DEFER_PERMIT }
        SummaryScheduler.runNow(context, "A.ogg", requestSeq = 4L)
        val before = only("A.ogg")
        assertEquals(1, before.runAttemptCount)
        script.next = { Outcome.SUCCESS }

        // The real release hook asks for the kick; the kick job's body then runs.
        runBlocking { HeavyModelPermit.withPermit(RunToken(RunKind.SWEEP, "x.ogg", RunEngine.ON_DEVICE)) {} }
        assertEquals(listOf(TranscriptionKick.Reason.PERMIT_RELEASE), reasons)
        assertEquals(1, runBlocking { TranscriptionKick.kick(context, TranscriptionKick.Reason.PERMIT_RELEASE) })

        val after = only("A.ogg")
        assertNotEquals(before.id, after.id)
        assertEquals(WorkInfo.State.SUCCEEDED, after.state)
        assertEquals("the rebuilt request started with a fresh back-off", 0, script.attempts.last())
        assertEquals(4L, SummaryScheduler.requestOf(after.tags)?.requestSeq)
    }

    @Test
    fun `a summary deferred for an unread store is not rebuilt by a kick while the stamp read fails, and is once it answers`() = runBlocking {
        script.next = { Outcome.DEFER_PERMIT }
        SummaryScheduler.runNow(context, "A.ogg")
        val before = only("A.ogg")
        // Its own failure is the store: the deferral the worker would have recorded for an unreadable delete-stamp table.
        TranscriptionDeferrals.clearSummary(context, before.id)
        TranscriptionDeferrals.recordSummary(context, before.id, TranscriptionDeferrals.Cause.STORE_UNREAD)
        script.next = { Outcome.SUCCESS }
        val originalStoreReads = TranscriptionKick.storeReads
        try {
            TranscriptionKick.storeReads = { _, _ -> true }
            TranscriptionKick.stampsRead = { false }

            assertEquals(0, TranscriptionKick.kick(context, TranscriptionKick.Reason.PERMIT_RELEASE))
            assertEquals("rebuilt by a kick whose own read happened to work", before.id, only("A.ogg").id)

            TranscriptionKick.stampsRead = { true }
            assertEquals(1, TranscriptionKick.kick(context, TranscriptionKick.Reason.PERMIT_RELEASE))
            assertNotEquals(before.id, only("A.ogg").id)
        } finally {
            TranscriptionKick.storeReads = originalStoreReads
        }
    }

    @Test
    fun `a summary that retried for a real failure is never kicked`() {
        script.next = { Outcome.REAL_FAILURE }
        SummaryScheduler.runNow(context, "A.ogg")
        val before = only("A.ogg")

        assertEquals(0, runBlocking { TranscriptionKick.kick(context, TranscriptionKick.Reason.PERMIT_RELEASE) })
        assertEquals(before.id, only("A.ogg").id)
    }

    @Test
    fun `an unread summary work list kicks nothing`() {
        SummaryScheduler.runNow(context, "A.ogg")
        val before = only("A.ogg")
        TranscriptionWorkList.unreadForTest = true

        assertEquals(0, runBlocking { TranscriptionKick.kick(context, TranscriptionKick.Reason.PERMIT_RELEASE) })
        TranscriptionWorkList.unreadForTest = false
        assertEquals(before.id, only("A.ogg").id)
    }

    @Test
    fun `a waiting summary keeps its count across a restart and is kicked after start, unknown summary entries go`() = runBlocking {
        SummaryScheduler.runNow(context, "A.ogg")
        val before = only("A.ogg")
        val unknown = UUID.randomUUID()
        TranscriptionDeferrals.recordSummary(context, unknown, TranscriptionDeferrals.Cause.PERMIT)
        script.next = { Outcome.SUCCESS }

        TranscriptionAppStart.run(context)

        assertEquals(null, prefs.all["summary:$unknown"])
        val after = only("A.ogg")
        assertNotEquals("the app-start kick did not restart the waiting summary", before.id, after.id)
        assertEquals(WorkInfo.State.SUCCEEDED, after.state)
    }
}
