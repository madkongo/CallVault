package com.baba.callvault.ui.common

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import com.baba.callvault.ui.theme.CallVaultTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class M3DropdownFieldTest {
    @get:Rule val rule = createComposeRule()

    private val a = OptionItem("a", "Keep it", "Stays when time runs out")
    private val b = OptionItem("b", "Delete it", "Deleted with its copy")
    private val c = OptionItem("c", "Locked", "Needs backup on", enabled = false)
    private val picked = mutableListOf<String>()

    private fun open() {
        rule.setContent {
            CallVaultTheme(darkTheme = false) {
                M3DropdownField("When", a, listOf(a, b, c), { picked += it.key })
            }
        }
        rule.onNodeWithText("When").performClick()
        rule.waitForIdle()
    }

    @Test
    fun selectedRowHasSelectedSemanticsAndCheck() {
        open()
        rule.onNode(isSelectedRow("Keep it")).assertIsSelected()
        rule.onNode(isSelectedRow("Delete it")).assertIsNotSelected()
        rule.onAllNodesWithTag(DROPDOWN_CHECK_TAG, useUnmergedTree = true).assertCountEquals(1)
    }

    @Test
    fun descriptionRenders() {
        open()
        rule.onNodeWithText("Deleted with its copy").assertExists()
    }

    @Test
    fun disabledOptionDoesNotCallBack() {
        open()
        rule.onNode(isSelectedRow("Locked")).assertIsNotEnabled().performClick()
        assertEquals(emptyList<String>(), picked)
    }

    @Test
    fun enabledOptionCallsBack() {
        open()
        rule.onNode(isSelectedRow("Delete it")).performClick()
        assertEquals(listOf("b"), picked)
    }

    private fun isSelectedRow(label: String) =
        androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected) and hasText(label)
}
