/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.settings.DeletingSettings
import com.baba.callvault.data.settings.DeletingSettings.Id
import com.baba.callvault.data.settings.SettingsImportPlan
import com.baba.callvault.data.settings.StoredSettingsCheck
import com.baba.callvault.system.diagnostics.LoggedSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #539 part C: the two trash settings, their reads, export and import, the stricter-import question and the log entries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TrashSettingsPlumbingTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val raw get() = context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)
    private lateinit var settings: PreferencesTrashSettings

    @Before fun setUp() {
        raw.edit().clear().commit()
        settings = PreferencesTrashSettings(context)
    }

    @Test
    fun `defaults are 30 days and ask each time`() {
        assertEquals(30, settings.keepDays())
        assertEquals(DeleteDefault.ASK, settings.deleteDefault())
        assertTrue(settings.isTrashOn)
    }

    @Test
    fun `written values read back`() {
        settings.setKeepDays(7)
        settings.setDeleteDefault(DeleteDefault.PERMANENT)
        assertEquals(7, settings.keepDays())
        assertEquals(DeleteDefault.PERMANENT, settings.deleteDefault())
        settings.setKeepDays(TrashSettings.KEEP_OFF)
        assertFalse(settings.isTrashOn)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a keep time that is not a choice is refused`() = settings.setKeepDays(45)

    @Test
    fun `an unreadable or unknown keep time reads as 30, never as Off`() {
        raw.edit().putString("trash_keep_days", "7").commit()
        assertEquals(30, settings.keepDays())
        raw.edit().putInt("trash_keep_days", 45).commit()
        assertEquals(30, settings.keepDays())
        raw.edit().putLong("trash_keep_days", 0L).commit()
        assertEquals(30, settings.keepDays())
    }

    @Test
    fun `an unreadable or unknown When I delete reads as Ask`() {
        raw.edit().putString("delete_default", "shred").commit()
        assertEquals(DeleteDefault.ASK, settings.deleteDefault())
        raw.edit().putInt("delete_default", 2).commit()
        assertEquals(DeleteDefault.ASK, settings.deleteDefault())
    }

    @Test
    fun `both are exported and come back through an import`() {
        settings.setKeepDays(60)
        settings.setDeleteDefault(DeleteDefault.TRASH)
        val json = AppPreferences(context).exportToJson()
        raw.edit().clear().commit()
        assertTrue(AppPreferences(context).importFromJson(json) > 0)
        // Into an empty phone: 60 days is not stricter than the default 30, and "trash" is not stricter than "ask".
        assertEquals(60, settings.keepDays())
        assertEquals(DeleteDefault.TRASH, settings.deleteDefault())
    }

    private fun file(vararg entries: Pair<String, String>) =
        """{"app":"CallVault","format":1,"settings":{${entries.joinToString(",") { """"${it.first}":${it.second}""" }}}}"""

    private fun ids(plan: SettingsImportPlan) = plan.deleting.map { it.id }

    @Test
    fun `an import that shortens the keep time or turns the trash off is asked first`() {
        val shorter = file("trash_keep_days" to """{"type":"int","value":7}""")
        assertEquals(listOf(Id.TRASH_KEEP), ids(SettingsImportPlan.build(shorter, mapOf("trash_keep_days" to 30))))
        assertEquals("from the default (nothing stored)", listOf(Id.TRASH_KEEP), ids(SettingsImportPlan.build(shorter, emptyMap())))
        val off = file("trash_keep_days" to """{"type":"int","value":0}""")
        assertEquals(listOf(Id.TRASH_KEEP), ids(SettingsImportPlan.build(off, mapOf("trash_keep_days" to 90))))
        val longer = file("trash_keep_days" to """{"type":"int","value":90}""")
        assertEquals(emptyList<Id>(), ids(SettingsImportPlan.build(longer, mapOf("trash_keep_days" to 30))))
        assertEquals("on from off keeps more", emptyList<Id>(), ids(SettingsImportPlan.build(shorter, mapOf("trash_keep_days" to 0))))
        assertEquals("unreadable now: asked", listOf(Id.TRASH_KEEP), ids(SettingsImportPlan.build(longer, mapOf("trash_keep_days" to "x"))))
    }

    @Test
    fun `an import that picks Always delete permanently is asked first, the others are not`() {
        val permanent = file("delete_default" to """{"type":"string","value":"permanent"}""")
        assertEquals(listOf(Id.TRASH_DELETE_DEFAULT), ids(SettingsImportPlan.build(permanent, emptyMap())))
        assertEquals(listOf(Id.TRASH_DELETE_DEFAULT), ids(SettingsImportPlan.build(permanent, mapOf("delete_default" to "trash"))))
        assertEquals(emptyList<Id>(), ids(SettingsImportPlan.build(permanent, mapOf("delete_default" to "permanent"))))
        val trash = file("delete_default" to """{"type":"string","value":"trash"}""")
        assertEquals(emptyList<Id>(), ids(SettingsImportPlan.build(trash, mapOf("delete_default" to "permanent"))))
    }

    @Test
    fun `an import value outside the choices is refused`() {
        val bad = file("trash_keep_days" to """{"type":"int","value":45}""", "delete_default" to """{"type":"string","value":"shred"}""")
        val plan = SettingsImportPlan.build(bad, emptyMap())
        assertFalse("trash_keep_days" in plan.accepted)
        assertFalse("delete_default" in plan.accepted)
    }

    @Test
    fun `both keys are deleting keys whose keep value is what the reader uses`() {
        assertTrue(DeletingSettings.TRASH_KEEP_DAYS in DeletingSettings.KEYS)
        assertTrue(DeletingSettings.DELETE_DEFAULT in DeletingSettings.KEYS)
        assertEquals(30, StoredSettingsCheck.keepValue("trash_keep_days"))
        assertEquals("ask", StoredSettingsCheck.keepValue("delete_default"))
    }

    @Test
    fun `both are named in the settings journal`() {
        assertNotNull(LoggedSetting.of("trash_keep_days"))
        assertNotNull(LoggedSetting.of("delete_default"))
    }
}
