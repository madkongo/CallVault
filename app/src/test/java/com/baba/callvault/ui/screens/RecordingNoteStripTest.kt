/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.baba.callvault.ui.theme.CallVaultTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** #688: the note strip on a recording's card: folded to two lines, More / Less, a tap opens the note. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecordingNoteStripTest {
    @get:Rule val rule = createComposeRule()

    private var opened = 0

    private fun show(note: String) {
        rule.setContent {
            CallVaultTheme(darkTheme = true) {
                RecordingNoteStrip(note, onOpen = { opened++ }, onLongPress = {}, modifier = Modifier.width(320.dp))
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun `a short note shows no More`() {
        show("waits for the diagnosis")
        rule.onNodeWithText("waits for the diagnosis").assertExists()
        rule.onNodeWithText("More ▾").assertDoesNotExist()
    }

    @Test
    fun `a long note folds and More unfolds it and Less folds it again`() {
        show("line one\nline two\nline three\nline four")
        rule.onNodeWithText("More ▾").assertExists().performClick()
        rule.onNodeWithText("Less ▴").assertExists().performClick()
        rule.onNodeWithText("More ▾").assertExists()
    }

    @Test
    fun `a tap on the text opens the note`() {
        show("call back on Monday")
        rule.onNodeWithTag(NOTE_STRIP_TEXT_TAG).performClick()
        assertEquals(1, opened)
    }

    @Test
    fun `a blank note draws nothing`() {
        show("   ")
        rule.onNodeWithTag(NOTE_STRIP_TEXT_TAG).assertDoesNotExist()
    }
}
