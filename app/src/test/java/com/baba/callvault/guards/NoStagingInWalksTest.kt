/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G16-A's source guards, each with a fixture that must trip it:
 * - `NoDurableOnCallPathsTest` (§2.2, r3 N8): no literal `durable = true` outside the worker files, and every note write names its
 *   `durable` (G02-E's primitives still default to true, so a call that leaves it out would fsync inline);
 * - `WaitingNoteWriterTest` (§2.2): no `writeText`/`writeBytes` on a note file outside StagingNote.kt;
 * - `AfterSaveSingleEntryTest` (§2.1): no new file calls both `StorageRouter.route` and `TranscriptionScheduler.transcribe*`;
 * - `NoStagingInWalksTest` (§2.4, r4 L1): every SAF walk (`DocumentFile.listFiles()` or a `buildChildDocumentsUriUsingTree` query)
 *   applies `RecordingNames.isNeverARecording`, or carries a `walk-filter:` reason; `java.io.File.listFiles()` is never matched.
 */
class NoStagingInWalksTest {

    // ---- NoStagingInWalks ----------------------------------------------------------------------------------------------

    private val documentWalk = Regex("""\.listFiles\(\)|buildChildDocumentsUriUsingTree\(""")

    internal fun walkViolations(path: String, src: String): List<String> {
        val usesDocumentFile = src.contains("androidx.documentfile")
        val lines = GuardKit.clean(src).code.lines()
        val raw = src.lines()
        val out = ArrayList<String>()
        lines.forEachIndexed { i, line ->
            val m = documentWalk.find(line) ?: return@forEachIndexed
            if (m.value.startsWith(".listFiles") && !usesDocumentFile) return@forEachIndexed // java.io.File only
            // A java.io.File directory in a file that also uses DocumentFile: the private staging or waiting directory.
            if (m.value.startsWith(".listFiles") && Regex("""(?i)dirOrNull\(|\bFile\(""").containsMatchIn(line.substring(0, m.range.first))) return@forEachIndexed
            val window = raw.subList(maxOf(0, i - 12), minOf(raw.size, i + 25)).joinToString("\n")
            if (!window.contains("isNeverARecording") && !window.contains("walk-filter:")) out += "$path:${i + 1}: ${line.trim()}"
        }
        return out
    }

    @Test
    fun `NoStagingInWalks - every SAF walk filters hidden and staging names`() {
        assertEquals(emptyList<String>(), GuardKit.mainSources().flatMap { (p, s) -> walkViolations(p, s) })
    }

    @Test
    fun `NoStagingInWalks - a DocumentFile walk without the predicate trips it, a java io walk does not`() {
        val saf = "import androidx.documentfile.provider.DocumentFile\nfun w(t: DocumentFile) { for (d in t.listFiles()) add(d.name) }"
        assertTrue(walkViolations("data/X.kt", saf).isNotEmpty())
        val query = "fun q() { val c = DocumentsContract.buildChildDocumentsUriUsingTree(f, id) }"
        assertTrue(walkViolations("data/Y.kt", query).isNotEmpty())
        val io = "import java.io.File\nfun w(dir: File) { dir.listFiles()?.forEach { it.delete() } }"
        assertTrue(walkViolations("data/Z.kt", io).isEmpty())
        val mixed = "import androidx.documentfile.provider.DocumentFile\nval n = { SafHelper.stagingDirOrNull(c)?.listFiles().orEmpty() }"
        assertTrue("a private directory next to DocumentFile code", walkViolations("data/W.kt", mixed).isEmpty())
    }
}
