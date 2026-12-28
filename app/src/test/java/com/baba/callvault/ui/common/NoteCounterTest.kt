/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.baba.callvault.ui.theme.CallVaultTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #688: the note counter reads "N / 500" and turns the error colour at the limit. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NoteCounterTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun `the counter shows N of 500 and turns the error colour at the limit`() {
        var below = Color.Unspecified
        var at = Color.Unspecified
        var error = Color.Unspecified
        var muted = Color.Unspecified
        rule.setContent {
            CallVaultTheme(darkTheme = true) {
                below = noteCounterColor(NoteLimit.MAX_CHARS - 1)
                at = noteCounterColor(NoteLimit.MAX_CHARS)
                error = MaterialTheme.colorScheme.error
                muted = MaterialTheme.colorScheme.onSurfaceVariant
                NoteCounter("x".repeat(21))
            }
        }
        rule.onNodeWithTag(NOTE_COUNTER_TAG).assertTextEquals("21 / 500")
        assertEquals(muted, below)
        assertEquals(error, at)
    }
}
