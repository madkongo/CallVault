/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.data.health.ExpectationHistory
import com.baba.callvault.data.health.HistoryWrites
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G12-A2 (design W3-G12 §3.1, §9 SettingsChangeJournalTest) on real preferences, through the real listener and the real writer: a burst
 * is one coalesced line; typed text, folder addresses and contact entries never appear; a runtime key says nothing; clear() is one
 * line. Every line survives the always-on redactor unchanged (nothing for it to take out).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsChangeJournalTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs = app.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)
    private var queued: Runnable? = null

    @Before
    fun setUp() {
        AlwaysOnWriter.resetForTest()
        prefs.edit().clear().commit()
        app.getSharedPreferences("cv_setup_health", Context.MODE_PRIVATE).edit().clear().commit()
        File(app.filesDir, "call_decisions.txt").delete()
        File(app.filesDir, "usb_debugging_events.txt").delete()
        queued = null
        // The burst window is the test's to close: the flush waits until the test's own writes are done.
        SettingsChangeJournal.scheduler = { queued = it }
        SettingsChangeJournal.install(app)
    }

    @After
    fun tearDown() {
        SettingsChangeJournal.forgetForTest()
        AlwaysOnWriter.resetForTest()
    }

    private fun journal(): List<String> {
        queued?.run()
        queued = null
        AlwaysOnWriter.flush()
        return CallDecisionJournal.readForReport(app).orEmpty().lines().filter { it.contains("settings changed:") || it.contains("settings import:") }
    }

    @Test
    fun `a change is one line naming the key and a switch value`() {
        AppPreferences(app).setAutoRecordOutgoingEnabled(false)
        val lines = journal()
        assertEquals(lines.toString(), 1, lines.size)
        assertTrue(lines.single(), lines.single().endsWith("settings changed: auto_record_outgoing=off"))
    }

    @Test
    fun `a burst becomes one line, at most twenty keys then plus n more`() {
        val e = prefs.edit()
        LoggedSetting.entries.filter { it.kind == LoggedSetting.Kind.SWITCH }.take(25).forEach { e.putBoolean(it.key, true) }
        e.commit()
        val lines = journal()
        assertEquals(lines.toString(), 1, lines.size)
        assertTrue(lines.single(), lines.single().endsWith(", +5 more"))
        assertEquals(20, Regex("""[a-z_]+=on""").findAll(lines.single()).count())
    }

    @Test
    fun `typed text, folder addresses and contact entries are never told`() {
        prefs.edit()
            .putString("file_name_template", "Sara_Cohen_{number}")
            .putString("recording_folder_uri", "content://com.android.externalstorage.documents/tree/primary%3ASaraPhotos")
            .putString("drive_folder_uri", "content://com.android.providers/tree/SecretFolder")
            .putStringSet("ignored_contacts_incoming", setOf("0544557278", "Dana", "Sara Cohen"))
            .putStringSet("voip_excluded_packages", setOf("com.secret.datingapp"))
            .commit()
        val text = journal().joinToString("\n")
        listOf("Sara", "Cohen", "0544557278", "Dana", "content", "primary", "Secret", "dating", "{number}").forEach { assertFalse("$it in $text", text.contains(it)) }
        assertTrue(text, text.contains("file_name_template=(text changed)"))
        assertTrue(text, text.contains("recording_folder_uri=(set)"))
        assertTrue(text, text.contains("ignored_contacts_incoming=3 items"))
        assertTrue(text, text.contains("voip_excluded_packages=1 items"))
        assertEquals("nothing for the redactor to take out", text, text.lines().joinToString("\n") { AlwaysOnRedactor.clean(it) })
    }

    @Test
    fun `a runtime key in the same file says nothing`() {
        prefs.edit().putString("available_update_tag", "v9.9.9").putInt("pairing_refusals", 3).commit()
        assertTrue(journal().isEmpty())
    }

    @Test
    fun `words come from a closed list and numbers are numbers`() {
        prefs.edit().putString("after_call_mode", "ask").putInt("min_duration_seconds", 10).putLong("storage_cap_bytes", 5_000_000_000L)
            .putString("transcription_language", "he").putString("audio_codec", "not-a-codec").commit()
        val line = journal().single()
        assertTrue(line, line.contains("min_duration_seconds=10 s"))
        assertTrue(line, line.contains("storage_cap_bytes=5000000000 bytes"))
        assertTrue(line, line.contains("transcription_language=he"))
        assertTrue(line, line.contains("audio_codec=?"))
        assertTrue(line, Regex("after_call_mode=[A-Z_]+").containsMatchIn(line))
    }

    @Test
    fun `a key removed reads cleared`() {
        prefs.edit().putBoolean("show_toasts", true).commit()
        journal()
        AlwaysOnWriter.resetForTest()
        File(app.filesDir, "call_decisions.txt").delete()
        prefs.edit().remove("show_toasts").commit()
        assertTrue(journal().single().endsWith("settings changed: show_toasts=(cleared)"))
    }

    @Test
    fun `clear is one line saying all settings were cleared`() {
        prefs.edit().putBoolean("show_toasts", true).commit()
        AlwaysOnWriter.resetForTest()
        File(app.filesDir, "call_decisions.txt").delete()
        prefs.edit().clear().commit()
        val lines = journal()
        assertEquals(lines.toString(), 1, lines.size)
        assertTrue(lines.single().endsWith("settings changed: all settings cleared"))
    }

    @Test
    fun `a change of the four expectation settings adds a boundary to the history, off the main thread`() {
        AppPreferences(app).setRecordingState(RecordingState.STOPPED)
        kotlinx.coroutines.runBlocking { HistoryWrites.lastForTest()?.join() }
        val loaded = ExpectationHistory.of(app).load()
        assertEquals(false, loaded.entries.last().boundary.state?.master)
        assertTrue("the change also left a reading", loaded.readings.isNotEmpty())
    }

    @Test
    fun `a settings import tells how many were applied and skipped, and which keys follow as one change`() {
        val json = """{"settings":{"show_toasts":{"type":"bool","value":false},"theme_mode":{"type":"string","value":"nope"}}}"""
        val outcome = AppPreferences(app).importFromJson(json)
        assertEquals(1, outcome)
        val text = journal().joinToString("\n")
        assertTrue(text, text.contains("settings import: 1 applied, 1 skipped"))
        assertTrue(text, text.contains("settings changed: show_toasts=off"))
    }
}
