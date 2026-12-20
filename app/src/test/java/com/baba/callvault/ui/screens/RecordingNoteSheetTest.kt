/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import com.baba.callvault.ui.theme.CallVaultTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #688 review M1 and L1: the list's note sheet edits a note only once it has been read, and it does not depend on the
 * row it was opened from.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordingNoteSheetTest {
    @get:Rule val rule = createComposeRule()

    private var note by mutableStateOf<String?>(null)
    private var label by mutableStateOf("Evgeny")
    private var shown by mutableStateOf(true)
    private val saves = mutableListOf<String>()

    private fun open() {
        rule.setContent {
            CallVaultTheme(darkTheme = true) {
                if (shown) RecordingNoteSheet(label, "a.ogg", note, onSave = { saves += it }, onDismiss = { shown = false })
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun `a sheet reopened before the note is read shows no field and saves nothing`() {
        open()
        rule.onNodeWithTag(NOTE_SHEET_FIELD_TAG).assertDoesNotExist()

        shown = false
        rule.waitForIdle()
        assertEquals(emptyList<String>(), saves)
    }

    @Test
    fun `once the note is read the field holds it whole and closing keeps it with the new words`() {
        open()
        note = "call back Monday"
        rule.waitForIdle()
        rule.onNodeWithTag(NOTE_SHEET_FIELD_TAG).assert(hasText("call back Monday", substring = true))

        // L1: the row behind the sheet changing (its label here) leaves the sheet and its draft alone.
        label = "Evgeny · BMW 2020"
        rule.onNodeWithTag(NOTE_SHEET_FIELD_TAG).performTextInput("ok ")
        rule.waitForIdle()
        rule.onNodeWithTag(NOTE_SHEET_FIELD_TAG).assert(hasText("call back Monday", substring = true))

        // Closing (Done after its hide animation, back or the scrim) disposes the sheet; the draft saves on the way out.
        // Done's slide-away itself is checked on the emulator: under Robolectric the hide did not finish (r2 job 1).
        shown = false
        rule.waitForIdle()
        assertTrue("saved: $saves", saves.isNotEmpty() && saves.last().contains("call back Monday") && saves.last().contains("ok"))
    }
}
