/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import androidx.compose.runtime.Composable
import com.baba.callvault.data.trash.DeleteChoice

/**
 * PART C owns this file. The delete dialog, layout B (owner pick 2026-12-09): a choice (Move to trash, selected by default /
 * Delete permanently, its red colour stated explicitly, never the M3 default) + ONE Delete button + "Remember my choice".
 * Footnote "Trash keeps it for N days." Shown only when [com.baba.callvault.data.trash.TrashDeleteRouter.mustAsk] is true; with
 * "Always trash" the caller shows a plain "Move to trash?" confirm, with "Always delete"/trash Off today's [DeleteRecordingDialog].
 *
 * @param count how many recordings (or texts) the delete covers; 1 for a single row.
 * @param keepDays the current keep setting, for the footnote.
 * @param onConfirm the chosen [DeleteChoice] and whether "Remember my choice" was ticked (the caller then saves it as the
 *   "When I delete" setting through TrashSettings.setDeleteDefault).
 */
@Composable
fun DeleteChoiceDialog(
    title: String,
    message: String,
    count: Int,
    keepDays: Int,
    onConfirm: (choice: DeleteChoice, remember: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    TODO("#539 part C: DeleteChoiceDialog (layout B)")
}
