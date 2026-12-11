/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import com.baba.callvault.data.settings.SettingsSchema
import org.junit.Assert.assertTrue
import org.junit.Test

/** G09-A H1: the Home card names a setting by the label of its Settings row; a key that is checked has to have one. */
class SettingLabelsTest {

    @Test
    fun `every key the settings check can list has a Settings row label, none falls back to its id`() {
        val missing = SettingsSchema.RULES.keys.filter { SettingLabels.of(it) == null }
        assertTrue("keys with no label row: $missing", missing.isEmpty())
    }
}
