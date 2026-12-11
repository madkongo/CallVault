/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.trash

import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.baba.callvault.data.trash.DeleteChoice
import com.baba.callvault.ui.common.DELETE_CHOICE_PERMANENT_TAG
import com.baba.callvault.ui.common.DELETE_CHOICE_REMEMBER_TAG
import com.baba.callvault.ui.common.DELETE_CHOICE_TRASH_TAG
import com.baba.callvault.ui.common.DeleteChoiceDialog
import com.baba.callvault.ui.theme.CallVaultTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #539 layout B: Move to trash is the default, the button names the choice, Remember my choice is passed on. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeleteChoiceDialogTest {
    @get:Rule val rule = createComposeRule()

    private val answers = mutableListOf<Pair<DeleteChoice, Boolean>>()

    private fun show(dark: Boolean = false) = rule.setContent {
        CallVaultTheme(darkTheme = dark) {
            DeleteChoiceDialog("Delete recording?", "Dana", count = 1, keepDays = 30, onConfirm = { c, r -> answers += c to r }, onDismiss = {})
        }
    }

    @Test
    fun `move to trash is selected first and the button says so`() {
        show()
        rule.onNodeWithTag(DELETE_CHOICE_TRASH_TAG).assertIsSelected()
        rule.onNodeWithTag(DELETE_CHOICE_PERMANENT_TAG).assertIsNotSelected()
        rule.onNodeWithText("Kept 30 days. You can restore it until then.").assertExists()
        rule.onNode(androidx.compose.ui.test.hasText("Move to trash") and androidx.compose.ui.test.hasClickAction() and
            !androidx.compose.ui.test.hasTestTag(DELETE_CHOICE_TRASH_TAG)).performClick()
        assertEquals(listOf(DeleteChoice.TRASH to false), answers)
    }

    @Test
    fun `choosing permanently and remember passes both on`() {
        show(dark = true)
        rule.onNodeWithTag(DELETE_CHOICE_PERMANENT_TAG).performClick()
        rule.onNodeWithTag(DELETE_CHOICE_REMEMBER_TAG).performClick()
        rule.onNodeWithText("You can change this in Settings, under Cleaning up.").assertExists()
        rule.onNode(androidx.compose.ui.test.hasText("Delete permanently") and androidx.compose.ui.test.hasClickAction() and
            !androidx.compose.ui.test.hasTestTag(DELETE_CHOICE_PERMANENT_TAG)).performClick()
        assertEquals(listOf(DeleteChoice.PERMANENT to true), answers)
    }
}
