/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.scrcpy.AudioSettingResolver
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G09-A H1 (the derived list, the write-back) and N3 (one resolver for the codec and the source). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StoredSettingsCheckTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val raw get() = app.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)

    @Before
    fun clear() { raw.edit().clear().commit() }

    @Test
    fun `a clean store lists nothing`() {
        raw.edit().putBoolean("auto_record_incoming", true).putInt("audio_bitrate", 24000).commit()
        assertEquals(emptyList<Any>(), StoredSettingsCheck.list(raw.all, 35))
    }

    @Test
    fun `each wrong-typed key is listed with its unambiguous reading, or none`() {
        raw.edit().putString("auto_record_incoming", "true").putInt("auto_record_outgoing", 1)
            .putString("audio_bitrate", "32000").putString("retention_local_days", "45").putLong("storage_cap_bytes", 5L).commit()
        val byKey = StoredSettingsCheck.list(raw.all, 35).associateBy { it.key }
        assertEquals(true, byKey.getValue("auto_record_incoming").reading)
        assertNull(byKey.getValue("auto_record_outgoing").reading)
        assertEquals(32000, byKey.getValue("audio_bitrate").reading)
        assertEquals("a deleting key has a reading for the confirmed Use", 45, byKey.getValue("retention_local_days").reading)
        assertTrue(byKey.getValue("retention_local_days").deleting)
        assertEquals(StoredSettingsCheck.StoredType.INT, StoredSettingsCheck.typeOf(1))
    }

    @Test
    fun `an unknown codec or source is listed and a known one is not`() {
        raw.edit().putString("audio_codec", "flac").putString("audio_source", "carrier-hotline").commit()
        val keys = StoredSettingsCheck.list(raw.all, 35).map { it.key }
        assertTrue("audio_codec" in keys && "audio_source" in keys)
        raw.edit().putString("audio_codec", ScrcpyAudioCodec.OPUS.cliKey).putString("audio_source", ScrcpyAudioSource.VOICE_CALL.cliKey).commit()
        assertEquals(emptyList<Any>(), StoredSettingsCheck.list(raw.all, 35))
    }

    @Test
    fun `the per-start write-back converts a non-deleting reading once and never a deleting key`() = runBlocking {
        raw.edit().putString("auto_record_incoming", "false").putString("audio_bitrate", "32000").putString("retention_local_days", "45").commit()
        StoredSettingsStart.run(app)
        assertEquals(false, raw.all["auto_record_incoming"])
        assertEquals(32000, raw.all["audio_bitrate"])
        assertEquals("a deleting setting is never converted", "45", raw.all["retention_local_days"])
        assertEquals(listOf("retention_local_days"), StoredSettingsCheck.list(raw.all, 35).map { it.key })
    }

    @Test
    fun `an already-unreadable filter at an update opens the window once at the update time`() = runBlocking {
        raw.edit().putString("ignore_contacts_mode_outgoing", "selected").putInt("ignored_contacts_outgoing", 3).commit()
        StoredSettingsStart.run(app)
        val since = raw.all["freeze_since"]
        assertTrue(since is Long)
        StoredSettingsStart.run(app)
        assertEquals("written once", since, raw.all["freeze_since"])
        assertTrue(DistributionFreeze.active(AppPreferences(app)))
    }

    @Test
    fun `the engine, the sidecar and the row resolve every stored key to the same entry and never throw`() {
        for (key in listOf("opus", "aac", "flac", "", "OPUS", "x")) {
            val resolved = AudioSettingResolver.codec(key)
            assertEquals(ScrcpyAudioCodec.entries.firstOrNull { it.cliKey == key } ?: ScrcpyAudioCodec.OPUS, resolved.value)
            assertEquals(if (ScrcpyAudioCodec.entries.any { it.cliKey == key }) AudioSettingResolver.Kind.KNOWN else AudioSettingResolver.Kind.UNKNOWN, resolved.kind)
        }
        assertEquals(AudioSettingResolver.Kind.UNKNOWN, AudioSettingResolver.source(null, 35).kind)
        assertEquals(ScrcpyAudioSource.VOICE_CALL, AudioSettingResolver.source("nope", 35).value)
        val debugOnly = ScrcpyAudioSource.entries.first { it.isDebugOnly }
        assertEquals(AudioSettingResolver.Kind.NOT_OFFERED, AudioSettingResolver.source(debugOnly.cliKey, 35).kind)
        assertEquals("a not-offered source is used as stored", debugOnly, AudioSettingResolver.source(debugOnly.cliKey, 35).value)
    }
}
