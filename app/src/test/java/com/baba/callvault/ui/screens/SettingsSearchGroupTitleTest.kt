/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Pre-release LOW 244 (OP9 2026-12-01): a search for a section title ("cleaning") finds the rows under that section. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsSearchGroupTitleTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val texts = SettingsSearch.textsFor(context)

    @Test
    fun `a section title finds every row of that section`() {
        val found = SettingsSearch.matchingRows(texts, "cleaning")
        val cleaningRows = SettingsGroups.rowsOf(SettingsGroup.CLEANING_UP).toSet()
        assertTrue("the Cleaning up section has rows", cleaningRows.isNotEmpty())
        assertEquals(emptySet<String>(), cleaningRows - found)
    }

    @Test
    fun `every section title finds its own rows`() {
        for (group in SettingsGroup.entries) {
            val title = context.getString(titleOf(group))
            val found = SettingsSearch.matchingRows(texts, title)
            assertEquals("$title", emptySet<String>(), SettingsGroups.rowsOf(group).toSet() - found)
        }
    }
}
