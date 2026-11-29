/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G09-A (BabApps N2-022): what a settings file may put under each key, through the real import. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsSchemaTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val raw get() = context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)

    private fun file(vararg entries: String) = """{"app":"CallVault","format":1,"settings":{${entries.joinToString(",")}}}"""
    private fun entry(key: String, type: String, value: String) = """"$key":{"type":"$type","value":$value}"""

    @Test
    fun `every exported key has a rule and every rule names an exported key`() {
        assertEquals(AppPreferences.EXPORTABLE_KEYS, SettingsSchema.RULES.keys)
    }

    /** One refused entry per row: (key, type, JSON value). Each must leave the stored value alone and count 0 applied. */
    private val refused = listOf(
        Triple("retention_local_days", "long", "45"),
        Triple("retention_local_days", "int", "45.7"),
        Triple("retention_local_days", "int", "\"45\""),
        Triple("retention_local_days", "int", "-1"),
        Triple("retention_local_days", "int", "36501"),
        Triple("retention_local_days", "int", "3000000000"),
        Triple("auto_record_incoming", "bool", "\"true\""),
        Triple("auto_record_incoming", "int", "1"),
        Triple("auto_record_incoming", "string", "\"true\""),
        Triple("audio_bitrate", "int", "12345"),
        Triple("audio_bitrate", "int", "0"),
        Triple("file_name_template", "string", "\"{nope}\""),
        Triple("file_name_template", "string", "\"a/b_{date}\""),
        Triple("theme_mode", "string", "\"sepia\""),
        Triple("start_page", "string", "\"nowhere\""),
        Triple("sync_schedule_mode", "string", "\"hourly\""),
        Triple("transcription_mode", "string", "\"always\""),
        Triple("transcription_model_id", "string", "\"gpt-9\""),
        Triple("transcription_language", "string", "\"klingon\""),
        Triple("summary_language", "string", "\"auto\""),
        Triple("audio_codec", "string", "\"flac\""),
        Triple("retention_time_hour", "int", "24"),
        Triple("sync_time_minute", "int", "60"),
        Triple("sync_day_of_week", "int", "0"),
        Triple("sync_day_of_week", "int", "8"),
        Triple("transcription_batch_limit", "int", "10001"),
        Triple("min_duration_seconds", "int", "3601"),
        Triple("storage_cap_bytes", "long", "-5"),
        Triple("storage_cap_bytes", "long", "1.5"),
        Triple("ignored_contacts_incoming", "set", "[1,2]"),
        Triple("ignored_contacts_incoming", "set", "\"[]\""),
        Triple("voip_excluded_packages", "set", "[\"" + "x".repeat(257) + "\"]"),
    )

    @Test
    fun `every refused row leaves the stored value alone and applies nothing`() {
        for ((key, type, value) in refused) {
            val prefs = AppPreferences(context)
            raw.edit().clear().commit()
            val applied = prefs.importFromJson(file(entry(key, type, value)))
            assertEquals("$key $type $value must be refused", 0, applied)
            assertTrue("$key must stay unset", !raw.contains(key))
        }
    }

    @Test
    fun `a debug-only audio source is refused and an offered one is applied`() {
        val prefs = AppPreferences(context)
        val debugOnly = ScrcpyAudioSource.entries.first { it.isDebugOnly }.cliKey
        assertEquals(0, prefs.importFromJson(file(entry("audio_source", "string", "\"$debugOnly\""))))
        assertEquals(1, prefs.importFromJson(file(entry("audio_source", "string", "\"voice-call\""))))
    }

    @Test
    fun `a fresh phone refuses a long for an int key so the next read cannot throw`() {
        val prefs = AppPreferences(context)
        prefs.importFromJson(file(entry("retention_local_days", "long", "45")))
        assertEquals(0, prefs.getRetentionLocalDays())
    }

    @Test
    fun `valid values of every family are applied in the reader's type`() {
        val prefs = AppPreferences(context)
        val applied = prefs.importFromJson(
            file(
                entry("retention_local_days", "int", "45"),
                entry("storage_cap_bytes", "long", "3221225472"),
                entry("auto_record_incoming", "bool", "false"),
                entry("theme_mode", "string", "\"dark\""),
                entry("audio_bitrate", "int", "32000"),
                entry("ignored_contacts_incoming", "set", "[\"+972501234567\"]"),
                entry("transcription_language", "string", "\"auto\""),
                entry("file_name_template", "string", "\"{contact_name}_{date}\""),
            ),
        )
        assertEquals(8, applied)
        assertEquals(45, prefs.getRetentionLocalDays())
        assertEquals(3221225472L, prefs.getStorageCapBytes())
        assertEquals(AppPreferences.ThemeMode.DARK, prefs.getThemeMode())
        assertEquals(setOf("+972501234567"), prefs.getIgnoredContactsIncoming())
    }

    @Test
    fun `keys that are not exported are ignored and a file that is not JSON reads as unreadable`() {
        val prefs = AppPreferences(context)
        assertEquals(0, prefs.importFromJson(file(entry("adb_paired", "bool", "true"))))
        assertEquals(-1, prefs.importFromJson("{nope"))
        assertEquals(-1, prefs.importFromJson("x".repeat(1_048_577)))
    }
}
