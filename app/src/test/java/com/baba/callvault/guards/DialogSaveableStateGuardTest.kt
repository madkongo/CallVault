package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G-5 (BabApps #402, CH04): a dialog or sheet whose open/value state is a plain `remember` loses it on rotation or a
 * process restart, and a durable action started from `rememberCoroutineScope()` dies with the composition. Ratchet per
 * ui/ file that shows a dialog. Pass by `rememberSaveable`, or by keeping the state in the ViewModel and running the
 * durable action there.
 */
class DialogSaveableStateGuardTest {

    object Scanner {
        private val dialog = Regex("""\b(?:AlertDialog|Dialog|ModalBottomSheet|BasicAlertDialog)\s*\(""")
        private val plainState = Regex("""\bremember\s*(?:\([^()]*\))?\s*\{\s*mutable\w*StateOf|\brememberCoroutineScope\s*\(\s*\)""")

        fun scan(path: String, src: String): List<Hit> {
            if (!path.replace('\\', '/').startsWith("ui/")) return emptyList()
            val cl = GuardKit.clean(src)
            if (!dialog.containsMatchIn(cl.masked)) return emptyList()
            return plainState.findAll(cl.masked).map { cl.hit(it.range.first) }.toList()
        }
    }

    @Test
    fun noNewPlainRememberInDialogFiles() {
        GuardKit.ratchet(
            "DialogSaveableState",
            "G-5: plain remember { mutableStateOf } or rememberCoroutineScope() in a ui/ file that shows a dialog or sheet.",
            GuardKit.mainSources().associate { (p, s) -> p to Scanner.scan(p, s) },
            "Fix: rememberSaveable, or state in the ViewModel; run durable actions on the ViewModel or the app scope.",
        )
    }

    @Test
    fun countsOnlyFilesThatShowADialog() {
        val withDialog = "fun A() { var x by remember { mutableStateOf(false) }; val s = rememberCoroutineScope(); AlertDialog(onDismissRequest = {}) }"
        val without = "fun B() { var x by remember { mutableStateOf(false) } }"
        val saveable = "fun C() { var x by rememberSaveable { mutableStateOf(false) }; AlertDialog(onDismissRequest = {}) }"
        assertEquals(2, Scanner.scan("ui/screens/A.kt", withDialog).size)
        assertEquals(0, Scanner.scan("ui/screens/B.kt", without).size)
        assertEquals(0, Scanner.scan("ui/screens/C.kt", saveable).size)
        assertEquals(0, Scanner.scan("data/A.kt", withDialog).size)
    }
}
