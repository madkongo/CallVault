/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G11 (CH04, L13, L8): any state that decides what a dialog's confirm destroys, or that the user typed or ticked, survives
 * recreation (rotation, dark mode, language, the app-lock swap). A plain `remember { mutableStateOf(...) }` inside a
 * `@Composable` whose name ends in `Dialog`, or anywhere in [LISTED] (the dialog files G11-A fixed), is lost on recreation.
 * Ratchet: today's sites are in guards/DialogSafetyState.txt with a reason each, and baselines only go down. Pass with
 * `rememberSaveable`, a ViewModel, or a process-level holder.
 */
class DialogSafetyStateTest {

    object Scanner {
        val LISTED = setOf(
            "ui/common/ContactSelectionDialog.kt", "ui/common/FileNameFormatDialog.kt",
            "ui/common/DeleteRecordingDialog.kt", "ui/common/OfflineRecordingDialog.kt",
        )
        private val plainState = Regex("""\bremember\s*(?:\([^()]*\))?\s*\{\s*mutable\w*StateOf""")

        fun scan(path: String, src: String): List<Hit> {
            val p = path.replace('\\', '/')
            if (!p.startsWith("ui/")) return emptyList()
            val cl = GuardKit.clean(src)
            if (p in LISTED) return plainState.findAll(cl.masked).map { cl.hit(it.range.first) }.toList()
            return GuardKit.functions(cl).filter { it.isComposable && it.name.endsWith("Dialog") }.flatMap { fn ->
                plainState.findAll(cl.masked.substring(fn.bodyStart, fn.bodyEnd + 1)).map { cl.hit(fn.bodyStart + it.range.first) }.toList()
            }.distinctBy { it.line }
        }
    }

    @Test
    fun noNewPlainRememberInDialogs() {
        GuardKit.ratchet(
            "DialogSafetyState",
            "G11 CH04: plain remember { mutableStateOf } in a @Composable *Dialog, or in a G11 dialog file; it is lost on recreation.",
            GuardKit.mainSources().associate { (p, s) -> p to Scanner.scan(p, s) },
            "Fix: rememberSaveable for small values (pin a destructive dialog to what it opened with), or the ViewModel / a process holder.",
        )
    }

    @Test
    fun theOldDeleteDialogLineTripsIt() {
        // DeleteRecordingDialog.kt:105 before G11-A: the scope reset to BOTH on rotation.
        val old = "@Composable\nfun DeleteCopiesDialog(item: Item) {\n    var scope by remember { mutableStateOf(DeleteScope.BOTH) }\n}\n"
        assertEquals(1, Scanner.scan("ui/common/DeleteRecordingDialog.kt", old).size)
        assertEquals(1, Scanner.scan("ui/screens/Other.kt", old).size)
        val saveable = "@Composable\nfun DeleteCopiesDialog(item: Item) {\n    var scope by rememberSaveable { mutableStateOf(DeleteScope.BOTH) }\n}\n"
        assertEquals(0, Scanner.scan("ui/screens/Other.kt", saveable).size)
        val notADialog = "@Composable\nfun Row(item: Item) {\n    var open by remember { mutableStateOf(false) }\n}\n"
        assertEquals(0, Scanner.scan("ui/screens/Other.kt", notADialog).size)
    }
}
