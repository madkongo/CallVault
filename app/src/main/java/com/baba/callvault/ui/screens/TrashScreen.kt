/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.runtime.Composable
import com.baba.callvault.data.transcripts.db.TrashTotals

/**
 * PART C owns this file. The Trash screen (design §1.3 step 3): rows grouped by "Deleted for good in N days", Restore and
 * ⋮ → Delete permanently per row, long-press selection (Restore / Delete permanently), top-bar Empty trash with a confirm naming
 * count and size, the empty state "Nothing in the trash.", and the Drive note. Reads [com.baba.callvault.data.trash.RecordingTrash].
 */
@Composable
fun TrashScreen(onBack: () -> Unit) {
    TODO("#539 part C: TrashScreen")
}

/** Home ⋮ menu row "Trash". */
@Composable
fun TrashMenuItem(onOpen: () -> Unit) {
    TODO("#539 part C: TrashMenuItem")
}

/**
 * Settings → Storage: "Trash · N calls · X MB" (opens the screen), "Keep deleted calls in the trash for" (Off/7/14/30/60/90, with
 * the F17 confirm when the new time makes entries due), and "When I delete" (Ask each time / Always move to trash / Always delete
 * permanently).
 */
@Composable
fun TrashSettingsRows(totals: TrashTotals, onOpenTrash: () -> Unit) {
    TODO("#539 part C: TrashSettingsRows")
}
