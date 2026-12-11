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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G09-A r1 findings 4 and 6: what the Home card's buttons write. "Keep" must never change what the app is doing right now. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsCardActionsTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val raw get() = app.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)
    private val prefs get() = AppPreferences(app)

    @Before
    fun clear() { raw.edit().clear().commit() }

    private fun itemFor(key: String) = StoredSettingsCheck.list(raw.all, 35).first { it.key == key }

    /** The getters the call path and the sweeps really read, for the switches whose fallback differs from their default. */
    private val getters: Map<String, (AppPreferences) -> Boolean> = mapOf(
        "carrier_recording_enabled" to { it.isCarrierRecordingEnabled() },
        "auto_record_incoming" to { it.isAutoRecordIncomingEnabled() },
        "auto_record_outgoing" to { it.isAutoRecordOutgoingEnabled() },
        "voip_recording_enabled" to { it.isVoipRecordingEnabled() },
        "voip_auto_start" to { it.isVoipAutoStartEnabled() },
        "record_from_answer" to { it.isRecordFromAnswerEnabled() },
        "ignore_anonymous_incoming" to { it.isIgnoreAnonymousIncomingEnabled() },
        "ignore_cross_country_incoming" to { it.isIgnoreCrossCountryIncomingEnabled() },
        "ignore_cross_country_outgoing" to { it.isIgnoreCrossCountryOutgoingEnabled() },
        "retention_linked" to { it.isRetentionLinked() },
    )

    @Test
    fun `use writes the reading only while the stored value is still the one shown`() {
        raw.edit().putString("audio_bitrate", "32000").commit()
        val item = itemFor("audio_bitrate")
        raw.edit().putString("audio_bitrate", "64000").commit()
        assertFalse(SettingsCardActions.use(prefs, item))
        assertEquals("64000", raw.all["audio_bitrate"])
        assertTrue(SettingsCardActions.use(prefs, itemFor("audio_bitrate")))
        assertEquals(64000, raw.all["audio_bitrate"])
    }

    @Test
    fun `keep leaves what every recording and skip switch reads right now unchanged`() {
        for ((key, getter) in getters) {
            for (stored in listOf<Any>(1, "true", "false", "maybe", 0L)) {
                raw.edit().clear().commit()
                val e = raw.edit()
                when (stored) { is Int -> e.putInt(key, stored); is Long -> e.putLong(key, stored); else -> e.putString(key, stored as String) }
                e.commit()
                val before = getter(prefs)
                assertTrue("$key $stored: the card lists it", StoredSettingsCheck.list(raw.all, 35).any { it.key == key })
                assertTrue(SettingsCardActions.keep(prefs, key))
                assertEquals("$key stored as $stored: Keep changed what the app does", before, getter(prefs))
                assertTrue("$key: Keep leaves a value of the reader's type or nothing", raw.all[key] == null || raw.all[key] is Boolean)
            }
        }
    }

    @Test
    fun `keep on a key that deletes writes the keep-everything value in the reader's type`() {
        raw.edit().putLong("retention_local_days", 45L).putString("storage_cap_bytes", "5").putInt("after_call_mode", 3).commit()
        for (key in listOf("retention_local_days", "storage_cap_bytes", "after_call_mode")) assertTrue(SettingsCardActions.keep(prefs, key))
        assertEquals(0, raw.all["retention_local_days"])
        assertEquals(0L, raw.all["storage_cap_bytes"])
        assertEquals(AppPreferences.AfterCallMode.KEEP.key, raw.all["after_call_mode"])
    }

    @Test
    fun `keep on every exported key leaves it readable, and never stricter than the fallback`() {
        val wrong: Map<SettingsSchema.Family, Any> = mapOf(
            SettingsSchema.Family.BOOL to 1, SettingsSchema.Family.INT to "zz", SettingsSchema.Family.LONG to "zz",
            SettingsSchema.Family.STRING to 7, SettingsSchema.Family.SET to 7,
        )
        for ((key, rule) in SettingsSchema.RULES) {
            raw.edit().clear().commit()
            val e = raw.edit()
            when (val v = wrong.getValue(rule.family)) { is Int -> e.putInt(key, v); else -> e.putString(key, v as String) }
            e.commit()
            assertTrue(key, SettingsCardActions.keep(prefs, key))
            val after = raw.all[key]
            assertTrue("$key: still unreadable after Keep ($after)", StoredSettingsCheck.list(raw.all, 35).none { it.key == key })
            if (key in DeletingSettings.KEYS) assertTrue("$key: a deleting key keeps everything", after == StoredSettingsCheck.keepValue(key))
        }
    }

    @Test
    fun `record everyone answers an unreadable filter and judges the window in one step`() {
        raw.edit().putInt("ignore_contacts_mode_incoming", 1).commit()
        assertTrue(SettingsCardActions.recordEveryone(prefs))
        assertEquals(AppPreferences.IgnoreContactsMode.NONE.key, raw.all["ignore_contacts_mode_incoming"])
        assertEquals(true, raw.all["freeze_reviewed"])
        assertTrue(raw.all["freeze_since"] is Long)
        assertTrue(DistributionFreeze.unknownUnits(raw.all).isEmpty())
    }

    @Test
    fun `keep all judges the window and leaves every setting as it was`() {
        raw.edit().putLong("freeze_since", 100L).putBoolean("show_toasts", false).commit()
        assertTrue(SettingsCardActions.keepAll(prefs))
        assertEquals(true, raw.all["freeze_reviewed"])
        assertEquals(100L, raw.all["freeze_since"])
        assertEquals(false, raw.all["show_toasts"])
    }
}
