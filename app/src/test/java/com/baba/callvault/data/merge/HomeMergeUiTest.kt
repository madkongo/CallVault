/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.merge

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import com.baba.callvault.ui.screens.HomeMergeResult
import com.baba.callvault.ui.screens.TrashUndoSnackbar
import com.baba.callvault.ui.theme.CallVaultTheme
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertTrue

class HomeMergeUiTest : HomeMergeFixture() {
    @get:Rule val rule = createComposeRule()

    private fun click(label: String) {
        rule.waitUntil(10000) { rule.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText(label).performClick()
    }

    // Compose idle alone can precede an IO dispatch. Join work caused by this click only.
    private fun clickAndSettle(label: String) {
        val scope = home.viewModelScope.coroutineContext.job
        val existing = scope.children.toSet()
        click(label)
        rule.waitForIdle()
        val started = scope.children.filterNot { it in existing }.toList()
        runBlocking { withTimeout(15000) { started.joinAll() } }
        rule.waitForIdle()
    }

    @Test fun explicitTrashUndo() {
        runBlocking { join() }
        rule.setContent { CallVaultTheme(darkTheme=false) { HomeMergeResult(home); TrashUndoSnackbar(home) } }
        clickAndSettle("Move originals to trash")
        assertEquals(listOf(partA,partB),home.trashSnack.value?.names)
        click(context.getString(com.baba.callvault.R.string.trash_snack_undo))
        rule.waitUntil(10000) { p.moves.size == 4 }
        assertTrue("dev/$partA" in p.files && "dev/$partB" in p.files)
        assertTrue(p.deletes.isEmpty())
    }

    @Test fun returnToHome() {
        runBlocking { join() }
        val visible = androidx.compose.runtime.mutableStateOf(true)
        rule.setContent { if (visible.value) CallVaultTheme(darkTheme=false) { HomeMergeResult(home) } }
        val button = "Move originals to trash"
        rule.waitUntil(10000) { rule.onAllNodesWithText(button).fetchSemanticsNodes().size == 1 }
        rule.runOnIdle { visible.value = false }
        rule.waitForIdle()
        published.last().writeBytes(ByteArray(100))
        rule.runOnIdle { visible.value = true }
        val warning = context.getString(com.baba.callvault.R.string.merge_check_outputs)
        rule.waitUntil(10000) { rule.onAllNodesWithText(warning).fetchSemanticsNodes().size == 1 }
        rule.onNodeWithText(button).assertDoesNotExist()
        assertTrue(p.moves.isEmpty())
    }

    @Test fun trashSplit() {
        val offer = runBlocking { split() }
        rule.setContent { CallVaultTheme(darkTheme=false) { HomeMergeResult(home) } }
        clickAndSettle("Move merged recording to trash")
        assertEquals(listOf(offer.items.single().displayName),home.trashSnack.value?.names)
        assertTrue(published.drop(1).all { "dev/" + it.name in p.files })
    }

    @Test fun closeSplit() {
        runBlocking { split() }
        rule.setContent { CallVaultTheme(darkTheme=false) { HomeMergeResult(home) } }
        rule.waitUntil(10000) { rule.onAllNodesWithText("Move merged recording to trash").fetchSemanticsNodes().size == 1 }
        val before = runBlocking { dao.getAll().map { it.displayName }.toSet() }
        val copies = p.files.keys.toSet()
        clickAndSettle("Close")
        assertNull(home.trashSnack.value)
        assertTrue(p.deletes.isEmpty())
        assertEquals(copies,p.files.keys)
        assertEquals(before,runBlocking { dao.getAll().map { it.displayName }.toSet() })
        assertTrue(MergeOffers.pending.value.isEmpty())
        assertTrue(p.moves.isEmpty())
    }
}
