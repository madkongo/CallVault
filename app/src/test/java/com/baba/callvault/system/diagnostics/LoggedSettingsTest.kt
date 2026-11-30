/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import com.baba.callvault.data.AppPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G12-A2 (design W3-G12 §3.1): the journal's setting list cannot fall behind the exported settings (a drift guard). */
class LoggedSettingsTest {

    @Test
    fun `every exported setting is a logged setting, so a new one cannot be forgotten`() {
        val missing = AppPreferences.EXPORTABLE_KEYS.filter { LoggedSetting.of(it) == null }
        assertTrue("exported but not in LoggedSetting: $missing", missing.isEmpty())
    }

    @Test
    fun `the list holds only exported keys and the five named extras`() {
        val extras = LoggedSetting.entries.map { it.key }.filter { it !in AppPreferences.EXPORTABLE_KEYS }.toSet()
        assertEquals(setOf("recording_state", "privileged_mode", "offline_recording_enabled", "recording_folder_uri", "drive_folder_uri"), extras)
    }

    @Test
    fun `keys are unique, short lower-case tokens a log key may be, and a word setting has its closed list`() {
        assertEquals(LoggedSetting.entries.size, LoggedSetting.entries.map { it.key }.toSet().size)
        LoggedSetting.entries.forEach { assertTrue(it.key, Regex("[a-z0-9][a-z0-9_.:-]{0,39}").matches(it.key)) }
        LoggedSetting.entries.filter { it.kind == LoggedSetting.Kind.WORD }.forEach { assertNotNull(it.key, it.words) }
        LoggedSetting.entries.filter { it.kind != LoggedSetting.Kind.WORD }.forEach { assertNull(it.key, it.words) }
    }

    @Test
    fun `a stored key that is runtime state is not a logged setting`() {
        listOf("available_update_tag", "pairing_refusals", "log_salt").forEach { assertNull(it, LoggedSetting.of(it)) }
        assertNull(LoggedSetting.of(null))
    }

    @Test
    fun `the four expectation keys are logged settings`() {
        LoggedSetting.EXPECTATION_KEYS.forEach { assertNotNull(it, LoggedSetting.of(it)) }
    }
}
