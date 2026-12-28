/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.baba.callvault.services.playback.PlaybackLevel
import com.baba.callvault.ui.theme.CallVaultTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #689, layout B1: the player card's Volume block shows the recording's own level and resets it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VolumeSectionTest {
    @get:Rule val rule = createComposeRule()

    private val saves = mutableListOf<PlaybackLevel>()

    private fun show(level: PlaybackLevel) = rule.setContent {
        CallVaultTheme {
            Column { VolumeSection(VolumeControls(level = level, onSave = { saves += it }), trouble = null) }
        }
    }

    @Test
    fun `a boosted recording shows its value and Reset brings it back to normal`() {
        show(PlaybackLevel(120, true))

        rule.onNodeWithText("120%", substring = true).assertExists()
        rule.onNodeWithText("Kept for this recording. The file itself is not changed.").assertExists()
        rule.onNodeWithText("Reset").assertIsEnabled().performClick()

        assertEquals(listOf(PlaybackLevel.NORMAL), saves)
    }

    @Test
    fun `at normal there is nothing to reset`() {
        show(PlaybackLevel.NORMAL)

        rule.onNodeWithText("100%", substring = true).assertExists()
        rule.onNodeWithText("Reset").assertIsNotEnabled()
    }

    @Test
    fun `the slider tells TalkBack its name and value`() {
        show(PlaybackLevel(120, false))

        rule.onNodeWithContentDescription("Volume")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "\u2066120%\u2069"))
    }

    @Test
    fun `the value keeps its percent sign last in a right-to-left language`() {
        show(PlaybackLevel(150, false))

        rule.onNodeWithText("\u2066150%\u2069").assertExists()
    }

    @Test
    fun `a quieter recording shows its percent and can be reset`() {
        show(PlaybackLevel(50, false))

        rule.onNodeWithText("\u206650%\u2069").assertExists()
        rule.onNodeWithText("Reset").assertIsEnabled().performClick()

        assertEquals(listOf(PlaybackLevel.NORMAL), saves)
    }
}
