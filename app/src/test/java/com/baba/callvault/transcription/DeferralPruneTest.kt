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
import androidx.work.WorkInfo
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.QueueTestKit.Outcome
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 Queue (B) `DeferralPruneTest` (§3.7, N2-149): entries for finished or unknown ids are removed at start; UNREAD keeps
 * them; the app-start order prune -> release -> kick keeps a waiting request's count, so it is kicked after start (the
 * transcription half of r3 R3-1; the summary half is in summary/SummaryKickTest).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeferralPruneTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val script = QueueTestKit.Script()
    private val prefs get() = context.getSharedPreferences("cv_transcription_deferrals", Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        QueueTestKit.reset(context)
        QueueTestKit.startWorkManager(workManagerRule, script)
    }

    @After
    fun tearDown() = QueueTestKit.reset(context)

    @Test
    fun `entries of finished or unknown work go at start, a live request's stay, an unknown summary's go too`() = runBlocking {
        script.next = { Outcome.SUCCESS }
        TranscriptionScheduler.runNow(context, "done.ogg", userRequested = true)
        val finished = QueueTestKit.tapInfos(context, "done.ogg").single()
        assertEquals(WorkInfo.State.SUCCEEDED, finished.state)
        TranscriptionScheduler.runNow(context, "live.ogg", requiresCharging = true, userRequested = true)
        val live = QueueTestKit.tapInfos(context, "live.ogg").single().id
        val unknown = UUID.randomUUID()
        listOf(finished.id, live, unknown).forEach {
            TranscriptionDeferrals.record(context, it, TranscriptionDeferrals.Cause.BUSY)
            TranscriptionDeferrals.storeSimVerdict(context, it, "CHOSEN|CHOSEN")
        }
        prefs.edit().putInt("summary:${UUID.randomUUID()}", 2).commit()

        TranscriptionAppStart.run(context)

        assertEquals(setOf(live.toString(), "sim:$live", "cause:$live"), prefs.all.keys.filterNot { it.startsWith("summary:") }.toSet())
        // r3 R3-1 (G10-D): the prune also reads the summary work, so a summary entry of no unfinished summary goes.
        assertEquals(0, prefs.all.keys.count { it.startsWith("summary:") })
    }

    @Test
    fun `an unread work list prunes nothing`() {
        val unknown = UUID.randomUUID()
        TranscriptionDeferrals.record(context, unknown, TranscriptionDeferrals.Cause.BUSY)
        TranscriptionWorkList.unreadForTest = true

        assertEquals(0, TranscriptionAppStart.pruneDeferrals(context))

        assertEquals(1, TranscriptionDeferrals.count(context, unknown))
    }

    @Test
    fun `a request waiting across a process restart is kicked after start`() = runBlocking {
        script.next = { Outcome.DEFER }
        TranscriptionScheduler.runNow(context, "A.ogg", userRequested = true)
        val waiting = QueueTestKit.tapInfos(context, "A.ogg").single()
        assertEquals(1, TranscriptionDeferrals.count(context, waiting.id))
        script.next = { Outcome.SUCCESS }

        TranscriptionAppStart.run(context)

        val after = QueueTestKit.tapInfos(context, "A.ogg").single()
        assertNotEquals("the prune dropped the live count, so the kick skipped it", waiting.id, after.id)
        assertNull(TranscriptionDeferrals.simVerdict(context, waiting.id))
    }
}
