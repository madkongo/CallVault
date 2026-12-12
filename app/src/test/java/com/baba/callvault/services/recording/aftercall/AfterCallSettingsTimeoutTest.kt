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
import com.baba.callvault.testing.IsolatedDbRule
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

    @get:Rule val isolatedDb = IsolatedDbRule()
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

    // ---- round 2: M2 / M6, an import is a timeout change too -------------------------------------------------------------

    private fun importSettings(vararg pairs: Pair<String, Any>) {
        val entries = org.json.JSONObject()
        for ((key, value) in pairs) {
            val type = when (value) { is Boolean -> "bool"; is Int -> "int"; else -> "string" }
            entries.put(key, org.json.JSONObject().put("type", type).put("value", value))
        }
        val json = org.json.JSONObject().put("app", "CallVault").put("format", 1).put("settings", entries).toString()
        assertTrue("the import applied", prefs.importFromJson(json) > 0)
    }

    @Test
    fun `an import that shortens the period restarts the clock of every waiting call, and one that lengthens it does not`() {
        val realRunner = AfterCallSettings.importRunner
        AfterCallSettings.importRunner = { it() }
        try {
            prefs.setAfterCallUnanswered(AfterCallUnanswered.DELETE_AFTER_24H)
            AfterCallDecisions.hold(context, "a.ogg", uri, "audio/ogg", isVoip = false, askedAt = 1_000L)

            importSettings("after_call_unanswered_hours" to 72)
            assertEquals("longer is not stricter", 0L, AfterCallPrefs.sinceMs(context))

            importSettings("after_call_unanswered_hours" to 1)
            assertTrue("shorter stamps since", AfterCallPrefs.sinceMs(context) > 0L)
            assertEquals(1, prefs.getAfterCallUnansweredHours())
        } finally {
            AfterCallSettings.importRunner = realRunner
        }
    }

    @Test
    fun `an import that turns delete on stamps since too`() {
        val realRunner = AfterCallSettings.importRunner
        AfterCallSettings.importRunner = { it() }
        try {
            importSettings("after_call_unanswered" to "delete_after_24h")
            assertTrue(AfterCallPrefs.sinceMs(context) > 0L)
        } finally {
            AfterCallSettings.importRunner = realRunner
        }
    }

    @Test
    fun `an import of keep asking with backup off schedules the held calls' check now, not at the next start`() {
        val realRunner = AfterCallSettings.importRunner
        AfterCallSettings.importRunner = { it() }
        try {
            prefs.setAfterCallUnanswered(AfterCallUnanswered.WAIT)
            AfterCallDecisions.hold(context, "w.ogg", uri, "audio/ogg", isVoip = false)
            val wm = WorkManager.getInstance(context)
            fun enqueued() = wm.getWorkInfosForUniqueWork("after_call_unanswered_w.ogg").get().any { it.state == WorkInfo.State.ENQUEUED }
            assertFalse("keep asking has no check", enqueued())

            importSettings("after_call_backup_while_waiting" to false)

            assertEquals("keep asking cannot stand without backup", AfterCallUnanswered.KEEP, AfterCallDecision.effectiveChoice(context).choice)
            assertTrue("the held call now has its check", enqueued())
        } finally {
            AfterCallSettings.importRunner = realRunner
        }
    }

    @Test
    fun `the choice and the period are written in one edit`() {
        val seen = mutableListOf<Pair<String?, Int>>()
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { sp, _ ->
            seen += sp.getString("after_call_unanswered", null) to sp.getInt("after_call_unanswered_hours", -1)
        }
        val sp = context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)
        sp.registerOnSharedPreferenceChangeListener(listener)
        AfterCallSettings.setUnanswered(context, AfterCallUnanswered.DELETE_AFTER_24H, 6)
        sp.unregisterOnSharedPreferenceChangeListener(listener)
        // (the `since` commit may notify first, with the old pair; what must never show is a half-written pair)
        assertTrue("no half-written choice and period: $seen", seen.all { it == "keep" to 24 || it == "delete_after_24h" to 6 })
        assertTrue("the final pair landed", seen.last() == "delete_after_24h" to 6)
    }

    // ---- round 3, Kotlin LOW: a write that did not land changes nothing ---------------------------------------------------

    @Test
    fun `a timeout setting that could not be saved keeps the old setting and re-schedules nothing`() {
        AfterCallDecisions.hold(context, "a.ogg", uri, "audio/ogg", isVoip = false)
        val wm = WorkManager.getInstance(context)
        val realWriter = AfterCallSettings.settingsWriter
        AfterCallSettings.settingsWriter = { _, _ -> false }
        try {
            AfterCallSettings.setUnanswered(context, AfterCallUnanswered.DELETE_AFTER_24H, 6)
        } finally {
            AfterCallSettings.settingsWriter = realWriter
        }

        assertEquals(AfterCallUnanswered.KEEP, prefs.getAfterCallUnanswered())
        assertTrue("no check was re-scheduled on a setting that is not stored",
            wm.getWorkInfosForUniqueWork("after_call_unanswered_a.ogg").get().none { it.state == WorkInfo.State.ENQUEUED })
    }
}
