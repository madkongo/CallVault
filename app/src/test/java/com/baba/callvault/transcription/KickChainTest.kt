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
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 Queue (B) `KickChainTest` (r2 M8): a tap chain of two redos with different languages -> the kick skips it and
 * both requests remain, in order; a single-member tap -> REPLACEd.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KickChainTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val script = QueueTestKit.Script()

    @Before
    fun setUp() {
        QueueTestKit.reset(context)
        QueueTestKit.startWorkManager(workManagerRule, script)
    }

    @After
    fun tearDown() = QueueTestKit.reset(context)

    @Test
    fun `a chain of two redos with different languages is skipped and both stay, in order`() {
        script.next = { Outcome.DEFER }
        TranscriptionScheduler.runNow(context, "A.ogg", language = "he", userRequested = true)
        TranscriptionScheduler.runNow(context, "A.ogg", language = "en", userRequested = true)
        val before = QueueTestKit.tapInfos(context, "A.ogg")
        val first = before.single { TranscriptionTags.parse(it.tags).language == "he" }
        val second = before.single { TranscriptionTags.parse(it.tags).language == "en" }
        assertEquals(WorkInfo.State.ENQUEUED, first.state)
        assertEquals(WorkInfo.State.BLOCKED, second.state)

        assertEquals(0, runBlocking { TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE) })

        val after = QueueTestKit.tapInfos(context, "A.ogg").associateBy { it.id }
        assertEquals("the first redo was replaced", WorkInfo.State.ENQUEUED, after.getValue(first.id).state)
        assertEquals("the follow-up redo was dropped or reordered", WorkInfo.State.BLOCKED, after.getValue(second.id).state)
        assertTrue(QueueTestKit.timeline(context).contains("kick skipped: chain"))
    }

    @Test
    fun `a single-member tap is replaced`() {
        script.next = { attempt -> if (attempt == 0) Outcome.DEFER else Outcome.SUCCESS }
        TranscriptionScheduler.runNow(context, "A.ogg", language = "he", userRequested = true)
        val before = QueueTestKit.tapInfos(context, "A.ogg").single()

        assertEquals(1, runBlocking { TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE) })

        assertNotEquals(before.id, QueueTestKit.tapInfos(context, "A.ogg").single().id)
    }
}
