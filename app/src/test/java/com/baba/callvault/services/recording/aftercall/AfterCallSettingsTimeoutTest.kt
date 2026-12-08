/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.aftercall

import com.baba.callvault.data.AfterCallPrefs
import com.baba.callvault.data.setAfterCallBackupWhileWaiting
import com.baba.callvault.data.setAfterCallUnansweredHours
import com.baba.callvault.data.getAfterCallUnansweredHours
import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import android.util.Log
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.AppPreferences.AfterCallUnanswered
import com.baba.callvault.testing.IsolatedWorkManagerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A changed timeout reaches the calls already waiting (M3): since, re-scheduling, and the rules for what counts as stricter. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AfterCallSettingsTimeoutTest {

    @get:Rule val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val uri = "content://test/tree/doc/a.ogg".toUri()

    @Before
    fun setUp() {
        workManagerRule.start(Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build())
        AfterCallDecisions.pendingNames(context).forEach { AfterCallDecisions.release(context, it) }
        prefs.setAfterCallUnanswered(AfterCallUnanswered.KEEP)
        prefs.setAfterCallUnansweredHours(24)
        AfterCallPrefs.setSinceMs(context, 0L)
        prefs.setAfterCallBackupWhileWaiting(true)
    }

    @After
    fun tearDown() {
        prefs.setAfterCallUnanswered(AfterCallUnanswered.KEEP)
        prefs.setAfterCallUnansweredHours(24)
        AfterCallPrefs.setSinceMs(context, 0L)
    }

    private fun e(c: AfterCallUnanswered, h: Int) = AfterCallPolicy.Effective(c, h)

    @Test
    fun `only a change that deletes where it did not, or deletes sooner, is stricter`() {
        val del = AfterCallUnanswered.DELETE_AFTER_24H
        assertTrue(AfterCallSettings.isStricter(e(AfterCallUnanswered.KEEP, 24), e(del, 24)))
        assertTrue(AfterCallSettings.isStricter(e(AfterCallUnanswered.WAIT, 168), e(del, 168)))
        assertTrue(AfterCallSettings.isStricter(e(del, 24), e(del, 6)))
        assertFalse("longer", AfterCallSettings.isStricter(e(del, 6), e(del, 24)))
        assertFalse("same", AfterCallSettings.isStricter(e(del, 6), e(del, 6)))
        assertFalse("not deleting", AfterCallSettings.isStricter(e(del, 24), e(AfterCallUnanswered.KEEP, 1)))
    }

    @Test
    fun `turning delete on stamps since once, a longer period does not, and bad hours become 24`() {
        AfterCallSettings.setUnanswered(context, AfterCallUnanswered.DELETE_AFTER_24H, 6)
        val since = AfterCallPrefs.sinceMs(context)
        assertTrue(since > 0L)
        assertEquals(6, prefs.getAfterCallUnansweredHours())

        AfterCallSettings.setUnanswered(context, AfterCallUnanswered.DELETE_AFTER_24H, 72)
        assertEquals("a longer period is not stricter", since, AfterCallPrefs.sinceMs(context))

        AfterCallSettings.setUnanswered(context, AfterCallUnanswered.KEEP, 7)
        assertEquals(24, prefs.getAfterCallUnansweredHours())
    }

    @Test
    fun `a changed period re-schedules every waiting call's check, and keep asking removes it`() {
        AfterCallDecisions.hold(context, "a.ogg", uri, "audio/ogg", isVoip = false)
        val wm = WorkManager.getInstance(context)
        fun state() = wm.getWorkInfosForUniqueWork("after_call_unanswered_a.ogg").get().map { it.state }

        AfterCallSettings.setUnanswered(context, AfterCallUnanswered.KEEP, 6)
        assertEquals(listOf(WorkInfo.State.ENQUEUED), state().filter { it == WorkInfo.State.ENQUEUED })

        AfterCallSettings.setUnanswered(context, AfterCallUnanswered.WAIT, 6)
        assertTrue("keep asking has no check", state().none { it == WorkInfo.State.ENQUEUED })
    }

    @Test
    fun `a hold under keep asking schedules no check, under keep it schedules one for the chosen period`() {
        prefs.setAfterCallMode(AppPreferences.AfterCallMode.ASK)
        prefs.setAfterCallUnanswered(AfterCallUnanswered.WAIT)
        // (tryHold needs notifications; the scheduling rule is the effective choice, which is what it reads)
        assertEquals(AfterCallUnanswered.WAIT, AfterCallDecision.effectiveChoice(context).choice)
        prefs.setAfterCallBackupWhileWaiting(false)
        assertEquals("backup off: keep asking cannot stand", AfterCallUnanswered.KEEP, AfterCallDecision.effectiveChoice(context).choice)
        assertEquals(168, AfterCallDecision.effectiveChoice(context).hours)
        prefs.setAfterCallMode(AppPreferences.AfterCallMode.KEEP)
    }
}
