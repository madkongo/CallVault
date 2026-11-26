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
 * G-6 (BabApps #431 follow-up): `.exists()`, `.canRead()` and `.isFile()` calls in main. On a `DocumentFile` each of them answers
 * `false` for ANY provider error (a lost grant, an unmounted card, a Drive glitch, a provider not ready at boot), so "false" does NOT
 * mean "gone". Acting on it, above all deleting the user's data, destroyed data for files that were still there. Ratchet per file.
 * Pass by asking the provider directly (`DocumentProbe.stateOf`: a FileNotFoundException or an empty answer is MISSING, anything
 * else is UNKNOWN), or, for a `java.io.File` in app-private storage where the answer is accurate, add a baseline line with the reason.
 */
class DocumentFileStateGuardTest {

    object Scanner {
        private val call = Regex("""\.(?:exists|canRead|isFile)\s*\(\s*\)""")

        fun scan(src: String): List<Hit> {
            val cl = GuardKit.clean(src)
            return call.findAll(cl.masked).map { cl.hit(it.range.first) }.toList()
        }
    }

    @Test
    fun noNewExistsCanReadOrIsFileCalls() {
        GuardKit.ratchet(
            "DocumentFileState",
            "G-6: .exists() / .canRead() / .isFile() in main; on a DocumentFile they are false for any provider error, not only for 'gone'.",
            GuardKit.mainSources().associate { (p, s) -> p to Scanner.scan(s) },
            "Fix: DocumentProbe.stateOf(context, uri) (MISSING only on FileNotFoundException or no rows; UNKNOWN is never 'gone'), or a baseline line for an app-private java.io.File.",
        )
    }

    @Test
    fun countsEachCallInCodeButNotInCommentsOrStrings() {
        val code = "fun a(d: DocumentFile, f: File) { if (!d.exists()) x(); val ok = f.isFile(); d.canRead() } // d.exists() \n val s = \"x.exists()\""
        assertEquals(3, Scanner.scan(code).size)
        assertEquals(0, Scanner.scan("fun b() { val e = exist() ; file.length() }").size)
    }
}
