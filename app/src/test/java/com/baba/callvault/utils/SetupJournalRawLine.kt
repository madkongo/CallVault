/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

/**
 * Test-only door into the setup journal's last stage (BabApps #484 SJ2): since the AppLogger feed went, only a typed line reaches the file
 * through [SetupLog], and a typed line cannot hold a private value. The tests that prove the journal's own redaction (layer two) must still
 * push a RAW, leaky line past the types, so they reach the journal's private `store`, exactly where the feed used to end.
 */
internal fun SetupJournal.storeRawForTest(tag: String, line: String) {
    SetupJournal::class.java.getDeclaredMethod("store", String::class.java, String::class.java)
        .apply { isAccessible = true }
        .invoke(SetupJournal, tag, line)
}
