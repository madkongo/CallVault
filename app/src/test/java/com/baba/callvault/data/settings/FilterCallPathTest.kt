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
import com.baba.callvault.services.recording.VoipIgnoredCallers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** G09-A F1 through the real wiring: a filter that cannot be read records the call, never skips it, and the freeze is on. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FilterCallPathTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val raw get() = app.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)

    @Before
    fun clear() { raw.edit().clear().commit() }

    @Test
    fun `an app call is recorded when the record-only list cannot be read, and the freeze is on`() {
        raw.edit().putBoolean("voip_apply_ignored_contacts", true)
            .putString("ignore_contacts_mode_incoming", "only_selected").putInt("record_only_contacts_incoming", 3).commit()
        val check = VoipIgnoredCallers.checkOffMain(app, "Dana Levi")
        assertFalse("an unreadable list must never skip the call", check.ignored)
        assertEquals(1, check.lines.size)
        assertTrue(check.lines.single().contains("recording"))
        assertTrue(DistributionFreeze.active(AppPreferences(app)))
    }

    @Test
    fun `an app call is recorded when its excluded packages cannot be read`() {
        raw.edit().putBoolean("voip_apply_ignored_contacts", true).putLong("voip_excluded_packages", 5L).commit()
        assertFalse(VoipIgnoredCallers.checkOffMain(app, "Dana Levi").ignored)
        assertTrue(DistributionFreeze.active(AppPreferences(app)))
    }

    @Test
    fun `answering the card with Record everyone makes the filter known and keeps the review`() {
        raw.edit().putString("ignore_contacts_mode_incoming", "only_selected").putInt("record_only_contacts_incoming", 3).commit()
        val prefs = AppPreferences(app)
        assertTrue(SettingsCardActions.read(prefs.rawValues(), 35).freeze is SettingsCardActions.Freeze.FilterUnknown)
        assertTrue(SettingsCardActions.recordEveryone(prefs))
        val now = prefs.rawValues()
        assertEquals("none", now["ignore_contacts_mode_incoming"])
        assertEquals(true, now["freeze_reviewed"])
        assertEquals(true, now["freeze_catchup"])
        assertTrue(now["freeze_since"] is Long)
        assertFalse("judged, so the freeze lifts", DistributionFreeze.active(prefs))
        assertTrue(DistributionFreeze.catchupOwed(now))
    }

    @Test
    fun `fixing the filter by hand writes until in the same commit and the freeze stays until the card answers`() {
        raw.edit().putString("ignore_contacts_mode_incoming", "only_selected").putInt("record_only_contacts_incoming", 3).commit()
        val prefs = AppPreferences(app)
        prefs.setIgnoreContactsModeIncoming(AppPreferences.IgnoreContactsMode.NONE)
        val now = prefs.rawValues()
        assertTrue(now["freeze_since"] is Long)
        assertTrue(now["freeze_until"] is Long)
        assertTrue("a window never reviewed is still frozen", DistributionFreeze.active(prefs))
        assertEquals(SettingsCardActions.Freeze.Unreviewed(now["freeze_since"] as Long, now["freeze_until"] as Long), SettingsCardActions.read(now, 35).freeze)
        assertTrue(SettingsCardActions.keepAll(prefs))
        assertFalse(DistributionFreeze.active(prefs))
    }

    @Test
    fun `a corrupt window has its own row and the user can lift it`() {
        raw.edit().putString("freeze_since", "yesterday").commit()
        val prefs = AppPreferences(app)
        assertTrue(DistributionFreeze.active(prefs))
        assertEquals(SettingsCardActions.Freeze.Corrupt, SettingsCardActions.read(prefs.rawValues(), 35).freeze)
        assertTrue(SettingsCardActions.resumeCorrupt(prefs))
        assertFalse(DistributionFreeze.active(prefs))
    }

    @Test
    fun `the unreadable-setting buttons write only a reading that is still current`() {
        raw.edit().putString("auto_record_incoming", "false").putLong("retention_local_days", 45L).commit()
        val prefs = AppPreferences(app)
        val list = StoredSettingsCheck.list(prefs.rawValues(), 35).associateBy { it.key }
        val bool = list.getValue("auto_record_incoming")
        assertEquals(false, bool.reading)
        raw.edit().putString("auto_record_incoming", "true").commit()
        assertFalse("the value moved since the card was drawn: nothing is written", SettingsCardActions.use(prefs, bool))
        assertEquals("true", raw.all["auto_record_incoming"])
        val days = list.getValue("retention_local_days")
        assertTrue(days.deleting)
        assertTrue(SettingsCardActions.keep(prefs, "retention_local_days"))
        assertEquals(0, raw.all["retention_local_days"])
    }

    @Test
    fun `no call-decision code reads a filter half on its own`() {
        // The rules moved out of CallSessionManager into AutoRecordRules (N2-019 r2); both files stay covered, and so does the unlock count.
        for (name in listOf("CallSessionManager.kt", "AutoRecordRules.kt", "../boot/BootUnlockJudge.kt")) {
            val src = File("src/main/java/com/baba/callvault/services/call/$name").takeIf { it.isFile }
                ?: File("app/src/main/java/com/baba/callvault/services/call/$name")
            val text = src.readText()
            for (half in listOf("getIgnoredContactsIncoming(", "getIgnoredContactsOutgoing(", "getRecordOnlyContactsIncoming(", "getRecordOnlyContactsOutgoing(")) {
                assertFalse("$name reads $half directly; use ContactFilterRead", text.contains(half))
            }
        }
    }
}
