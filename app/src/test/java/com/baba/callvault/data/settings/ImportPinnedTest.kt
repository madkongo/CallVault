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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G09-A design §2.3: the apply re-reads what the dialog showed and writes nothing when it moved. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ImportPinnedTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val raw get() = context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)

    @Before
    fun clear() { raw.edit().clear().commit() }

    private fun file(vararg entries: String) = """{"settings":{${entries.joinToString(",")}}}"""
    private fun int(key: String, v: Int) = """"$key":{"type":"int","value":$v}"""
    private fun bool(key: String, v: Boolean) = """"$key":{"type":"bool","value":$v}"""

    @Test
    fun `apply writes the accepted keys and reports how many`() {
        val prefs = AppPreferences(context)
        val plan = SettingsImportPlan.build(file(int("retention_time_hour", 4), bool("show_toasts", false)), prefs.currentSettings())
        val outcome = SettingsImportPlan.applyPinned(prefs, plan, emptySet())
        assertEquals(SettingsImportPlan.Outcome.Applied(2), outcome)
        assertEquals(4, prefs.getRetentionTimeHour())
    }

    @Test
    fun `a deleting setting that moved after the dialog was built writes nothing at all`() {
        val prefs = AppPreferences(context)
        prefs.setRetentionLocalDays(30)
        val plan = SettingsImportPlan.build(file(int("retention_local_days", 7), int("retention_time_hour", 4)), prefs.currentSettings())
        prefs.setRetentionLocalDays(14) // the user changed it while the dialog was open
        val outcome = SettingsImportPlan.applyPinned(prefs, plan, emptySet())
        assertEquals(SettingsImportPlan.Outcome.Changed, outcome)
        assertEquals(14, prefs.getRetentionLocalDays())
        assertTrue("no other key was written either", !raw.contains("retention_time_hour"))
    }

    @Test
    fun `import without these leaves the stricter keys and the link behind`() {
        val prefs = AppPreferences(context)
        val plan = SettingsImportPlan.build(
            file(bool("retention_linked", true), int("retention_local_days", 30), int("retention_drive_days", 30), int("retention_time_hour", 4)),
            prefs.currentSettings(),
        )
        val outcome = SettingsImportPlan.applyPinned(prefs, plan, plan.strictKeys)
        assertEquals(SettingsImportPlan.Outcome.Applied(1), outcome)
        assertEquals(0, prefs.getRetentionLocalDays())
        assertEquals(0, prefs.getRetentionDriveDays())
        assertTrue(!raw.contains("retention_linked"))
        assertEquals(4, prefs.getRetentionTimeHour())
    }

    @Test
    fun `an unreadable file applies nothing`() {
        val prefs = AppPreferences(context)
        val plan = SettingsImportPlan.build("{nope", prefs.currentSettings())
        assertEquals(SettingsImportPlan.Outcome.Unreadable, SettingsImportPlan.applyPinned(prefs, plan, emptySet()))
    }
}
