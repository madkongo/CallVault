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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertTrue

class HomeMergeUiTest : HomeMergeFixture() {
    @get:Rule val rule = createComposeRule()

    override val overrideMain = false

    // ProcessScope posts completion back to viewModelScope. Keep the UI thread available
    // for that callback and for the return from the provider checks in produceState.
    private fun awaitMain(timeout: Long, ready: () -> Boolean) {
        rule.waitUntil(timeout) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            ready()
        }
    }

    private fun createOffer(create: suspend () -> MergeOffer) = runBlocking {
        val result = async(Dispatchers.IO) { create() }
        awaitMain(15000) { result.isCompleted }
        result.await()
    }

    override fun stopHome() {
        val scope = home.viewModelScope.coroutineContext.job
        scope.cancel()
        awaitMain(30000) { scope.isCompleted }
    }

    private fun awaitButton(label: String) {
        awaitMain(10000) { rule.onAllNodesWithText(label).fetchSemanticsNodes().size == 1 }
    }

    private fun click(label: String) {
        awaitButton(label)
        rule.onNodeWithText(label).performClick()
    }

    // Compose idle alone can precede an IO dispatch. Join work caused by this click only.
    private fun clickAndSettle(label: String) {
        val scope = home.viewModelScope.coroutineContext.job
        val existing = scope.children.toSet()
        click(label)
        rule.waitForIdle()
        val started = scope.children.filterNot { it in existing }.toList()
        awaitMain(15000) { started.all { it.isCompleted } }
        rule.waitForIdle()
    }

    @Test fun changedSourceShowsRefusal() {
        beforePublish = { p.audio.getValue("dev/$partB").writeBytes(ByteArray(50) { 3 }) }
        createOffer { join() }
        rule.setContent { CallVaultTheme(darkTheme=false) { HomeMergeResult(home) } }
        val warning = context.getString(com.baba.callvault.R.string.merge_check_selection)
        val button = "Move originals to trash"
        awaitMain(10000) {
            listOf(warning, button).any { rule.onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() }
        }
        rule.onNodeWithText(warning).assertExists()
        rule.onNodeWithText(button).assertDoesNotExist()
        assertTrue(p.moves.isEmpty())
        assertTrue(p.deletes.isEmpty())
    }

    @Test fun explicitTrashUndo() {
        createOffer { join() }
        rule.setContent { CallVaultTheme(darkTheme=false) { HomeMergeResult(home); TrashUndoSnackbar(home) } }
        clickAndSettle("Move originals to trash")
        assertEquals(listOf(partA,partB),home.trashSnack.value?.names)
        clickAndSettle(context.getString(com.baba.callvault.R.string.trash_snack_undo))
        awaitMain(10000) { p.moves.size == 4 }
        assertTrue("dev/$partA" in p.files && "dev/$partB" in p.files)
        assertTrue(p.deletes.isEmpty())
    }

    @Test fun returnToHome() {
        createOffer { join() }
        val visible = androidx.compose.runtime.mutableStateOf(true)
        rule.setContent { if (visible.value) CallVaultTheme(darkTheme=false) { HomeMergeResult(home) } }
        val button = "Move originals to trash"
        awaitButton(button)
        rule.runOnIdle { visible.value = false }
        rule.waitForIdle()
        published.last().writeBytes(ByteArray(100))
        rule.runOnIdle { visible.value = true }
        val warning = context.getString(com.baba.callvault.R.string.merge_check_outputs)
        awaitMain(10000) { rule.onAllNodesWithText(warning).fetchSemanticsNodes().size == 1 }
        rule.onNodeWithText(button).assertDoesNotExist()
        assertTrue(p.moves.isEmpty())
    }

    @Test fun trashSplit() {
        val offer = createOffer { split() }
        rule.setContent { CallVaultTheme(darkTheme=false) { HomeMergeResult(home) } }
        clickAndSettle("Move merged recording to trash")
        assertEquals(listOf(offer.items.single().displayName),home.trashSnack.value?.names)
        assertTrue(published.drop(1).all { "dev/" + it.name in p.files })
    }

    @Test fun closeSplit() {
        createOffer { split() }
        rule.setContent { CallVaultTheme(darkTheme=false) { HomeMergeResult(home) } }
        awaitButton("Move merged recording to trash")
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
