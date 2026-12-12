/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import com.baba.callvault.testing.SourceBlock
import com.baba.callvault.transcription.model.TranscriptionModel
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G10 §11 Small (F) `ModelRowsDeleteConfirmTest` (§7.1, N2-117): the Installed row's Delete asks first, pinned to the model id it
 * was opened for, with a saveable open state, in Settings AND the wizard (both draw [TranscriptionModelRows]).
 */
class ModelRowsDeleteConfirmTest {

    private val large = TranscriptionModel.LARGE_V3_TURBO_Q8_0
    private val small = TranscriptionModel.SMALL_Q5_1

    @Test
    fun `the confirm belongs only to the model id it was opened for`() {
        assertTrue(ModelDeleteConfirm.isOpenFor(large.id, large))
        assertFalse("a changed model id while open must ask again", ModelDeleteConfirm.isOpenFor(large.id, small))
        assertFalse("nothing open", ModelDeleteConfirm.isOpenFor(null, large))
    }

    @Test
    fun `the Installed row opens the confirm and never deletes on the tap`() {
        val installed = SourceBlock.after("ui/screens/ModelRows.kt", Regex("""ModelDownloadState\.Installed\s*->"""))
        assertFalse("the Installed row deletes on the tap: $installed", installed.contains("onDelete(model)"))
        assertTrue("the Installed row does not use the confirm row: $installed", installed.contains("InstalledModelDeleteRow("))
    }

    @Test
    fun `the confirm row is pinned, saveable, and deletes only the model it was opened for`() {
        val row = SourceBlock.after("ui/screens/ModelRows.kt", Regex("""fun InstalledModelDeleteRow\("""))
        assertTrue("the open state is not saveable (rotation drops it)", row.contains("rememberSaveable"))
        assertTrue("no ConfirmDialog", row.contains("ConfirmDialog("))
        assertTrue("the dialog is not pinned to the model id", row.contains("ModelDeleteConfirm.isOpenFor("))
        val confirm = SourceBlock.after(row, Regex("""onConfirm\s*="""), "InstalledModelDeleteRow")
        assertTrue("the confirm does not re-check the pinned id before deleting: $confirm", confirm.contains("ModelDeleteConfirm.isOpenFor("))
        assertTrue("the confirm does not delete: $confirm", confirm.contains("onDelete("))
    }

    @Test
    fun `Settings and the wizard both draw these rows`() {
        listOf("ui/screens/SettingsTranscriptionSection.kt", "ui/screens/wizard/WizardModelsStep.kt").forEach { path ->
            assertTrue("$path does not use TranscriptionModelRows", SourceBlock.file(path).contains("TranscriptionModelRows("))
        }
    }
}
