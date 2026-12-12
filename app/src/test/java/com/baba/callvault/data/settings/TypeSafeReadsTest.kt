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
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G09-A design §3.3-3.4: a stored value of the wrong type never throws on the call path, and never records less or deletes more. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TypeSafeReadsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val raw get() = context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)
    private val prefs get() = AppPreferences(context)

    @Before
    fun clear() { raw.edit().clear().commit() }

    @Test
    fun `a recording switch stored as the wrong type still records`() {
        raw.edit().putInt("auto_record_incoming", 1).putString("auto_record_outgoing", "yes").putLong("carrier_recording_enabled", 0L).commit()
        assertEquals(true, prefs.isAutoRecordIncomingEnabled())
        assertEquals(true, prefs.isAutoRecordOutgoingEnabled())
        assertEquals(true, prefs.isCarrierRecordingEnabled())
    }

    @Test
    fun `the strings true and false read as booleans for a key that does not delete`() {
        raw.edit().putString("auto_record_incoming", "false").putString("show_toasts", "true").commit()
        assertEquals(false, prefs.isAutoRecordIncomingEnabled())
        assertEquals(true, prefs.isShowToastsEnabled())
    }

    @Test
    fun `a skip switch stored as the wrong type skips nothing`() {
        raw.edit().putInt("ignore_cross_country_incoming", 1).putInt("record_from_answer", 1).commit()
        assertEquals(false, prefs.isIgnoreCrossCountryIncomingEnabled())
        assertEquals(false, prefs.isRecordFromAnswerEnabled())
    }

    @Test
    fun `a deleting setting stored as the wrong type is never converted and keeps everything`() {
        raw.edit().putLong("retention_local_days", 45L).putString("retention_drive_days", "45").putString("storage_cap_bytes", "3221225472")
            .putString("min_duration_seconds", "10").putString("retention_linked", "true").commit()
        assertEquals(0, prefs.getRetentionLocalDays())
        assertEquals(0, prefs.getRetentionDriveDays())
        assertEquals(0L, prefs.getStorageCapBytes())
        assertEquals(0, prefs.getMinDurationSeconds())
        assertEquals(false, prefs.isRetentionLinked())
    }

    @Test
    fun `an unambiguous number of the other width is read, an out-of-range one is not`() {
        raw.edit().putString("audio_bitrate", "32000").commit()
        assertEquals(32000, prefs.getAudioBitRate())
        raw.edit().putLong("audio_bitrate", 64000L).commit()
        assertEquals(64000, prefs.getAudioBitRate())
        raw.edit().putString("audio_bitrate", "12345").commit()
        assertEquals(AppPreferences.DefaultsValue.AUDIO_BITRATE, prefs.getAudioBitRate())
    }

    @Test
    fun `a set stored as a JSON array string is read as the set`() {
        raw.edit().putString("ignored_contacts_incoming", "[\"+972501234567\",\"+972507654321\"]").commit()
        assertEquals(setOf("+972501234567", "+972507654321"), prefs.getIgnoredContactsIncoming())
        raw.edit().putString("ignored_contacts_outgoing", "{nope").commit()
        assertEquals(emptySet<String>(), prefs.getIgnoredContactsOutgoing())
    }

    @Test
    fun `a string setting stored as another type falls back to its default instead of throwing`() {
        raw.edit().putInt("theme_mode", 3).putInt("ignore_contacts_mode_incoming", 2).commit()
        assertEquals(AppPreferences.ThemeMode.SYSTEM, prefs.getThemeMode())
        assertEquals(AppPreferences.IgnoreContactsMode.NONE, prefs.getIgnoreContactsModeIncoming())
    }
}
