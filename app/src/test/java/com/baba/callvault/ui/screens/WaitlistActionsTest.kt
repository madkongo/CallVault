/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The screen's answers across a recreation (review r1, 2026-12-09): a Delete made just before a rotation must survive the first frame
 * of the new screen, and a Delete already handed to the store can no longer be undone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WaitlistActionsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun call(name: String) = WaitCall(name, who = null, number = null, app = null, direction = null, startedAtMs = 0, durationMs = 0, decideAtMs = null)

    /** What rememberSaveable hands back after a rotation: a pending Delete and a selection. */
    private val restored = WaitlistUi(selected = setOf("a.ogg"), marks = WaitingListModel().delete("b.ogg", 1_000))

    @Test
    fun `the first frame after a rotation, before the store is read, keeps the pending Delete and the selection`() {
        val ui = mutableStateOf(restored)
        val actions = WaitlistActions(context, ui, mutableStateOf(emptySet()), openedAt = 0, onClose = {})
        actions.onRows(emptyList(), loaded = false)
        assertEquals(restored, ui.value)
    }

    @Test
    fun `a real read still drops what left the store`() {
        val ui = mutableStateOf(restored)
        val actions = WaitlistActions(context, ui, mutableStateOf(emptySet()), openedAt = 0, onClose = {})
        actions.onRows(listOf(call("a.ogg")), loaded = true)
        assertEquals(WaitlistUi(selected = setOf("a.ogg")), ui.value)
    }

    @Test
    fun `a Delete already handed to the store cannot be undone`() {
        val ui = mutableStateOf(restored)
        val committing = mutableStateOf(setOf("b.ogg"))
        val actions = WaitlistActions(context, ui, committing, openedAt = 0, onClose = {})
        actions.undo("b.ogg")
        assertTrue("the mark stays: the row must not come back while its delete runs", "b.ogg" in ui.value.marks.pending)
    }

    @Test
    fun `Undo all leaves the Deletes already handed over`() {
        val ui = mutableStateOf(WaitlistUi(marks = WaitingListModel().deleteAll(listOf("b.ogg", "c.ogg"), 1_000)))
        val actions = WaitlistActions(context, ui, mutableStateOf(setOf("b.ogg")), openedAt = 0, onClose = {})
        actions.undoAll()
        assertEquals(setOf("b.ogg"), ui.value.marks.pending.keys)
    }
}
