/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault

import com.baba.callvault.data.transcripts.CascadeReason

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * BabApps #431: nothing deletes a recording's user data (star, tags, note, transcript, summary) by accident.
 *
 * Every call that can cascade (`TranscriptCascade.deleteFor`, `RecordingCatalog.removeName`, `RecordingCatalog.removeCopyByUri`)
 * must name WHY, as a literal `CascadeReason.X` (or, for `removeCopyByUri` only, `reason = null` meaning "forget the row,
 * keep the data"). And a file in `data/merge/` or `DriveCatalogRepair` that cascades must first carry (`UserDataCarrier.carry`)
 * or park (`ForgottenRecordings.park`) the data, so a merge or a repair can never drop what the user marked.
 */
class CascadeReasonGuardTest {

    private val roots: List<File> = listOf("src/main", "src/debug", "app/src/main", "app/src/debug")
        .map { File(it, "java/com/baba/callvault") }.filter { it.isDirectory }

    private val cascadingCall = Regex("""(TranscriptCascade\s*\.\s*deleteFor|RecordingCatalog\s*\.\s*(removeName|removeCopyByUri))\s*\(""")

    private fun stripped(src: String) = src.replace(Regex("""/\*[\s\S]*?\*/"""), "").replace(Regex("""//[^\n]*"""), "")

    private fun files() = roots.flatMap { r -> r.walkTopDown().filter { it.isFile && it.extension == "kt" }.map { r to it }.toList() }

    /** The argument text of the call that starts at the "(" ending [m], balanced. */
    internal fun argsOf(src: String, m: MatchResult): String {
        var depth = 1
        var i = m.range.last + 1
        while (i < src.length && depth > 0) {
            when (src[i]) { '(' -> depth++; ')' -> depth-- }
            i++
        }
        return src.substring(m.range.last + 1, (i - 1).coerceAtLeast(m.range.last + 1))
    }

    /** The API's own forwarding (`reason` passed on by the function that received it) is allowed only in these files. */
    private val forwarders = setOf("data/recordings/RecordingCatalog.kt", "data/recordings/RecordingsRepository.kt")

    internal fun hasLiteralReason(args: String, path: String = ""): Boolean =
        Regex("""CascadeReason\s*\.\s*[A-Z_]+""").containsMatchIn(args) || Regex("""reason\s*=\s*null""").containsMatchIn(args) ||
            (path in forwarders && Regex("""(^|,)\s*reason\s*$""").containsMatchIn(args.trim()))

    @Test fun `the scan sees the main sources`() {
        assertTrue(roots.isNotEmpty())
        assertTrue(files().any { (r, f) -> f.relativeTo(r).path == "data/transcripts/TranscriptCascade.kt" })
    }

    @Test fun `every cascading call names a literal reason`() {
        val bad = mutableListOf<String>()
        for ((r, f) in files()) {
            val src = stripped(f.readText())
            for (m in cascadingCall.findAll(src)) {
                if (!hasLiteralReason(argsOf(src, m), f.relativeTo(r).path)) bad += "${f.relativeTo(r).path}: ${m.value}"
            }
        }
        assertEquals("These calls cascade without a literal CascadeReason: $bad", emptyList<String>(), bad)
    }

    @Test fun `a merge or drive repair cascades only after a carry or a park`() {
        val bad = mutableListOf<String>()
        for ((r, f) in files()) {
            val path = f.relativeTo(r).path
            if (!(path.startsWith("data/merge/") || path == "data/recordings/DriveCatalogRepair.kt")) continue
            val src = stripped(f.readText())
            val first = cascadingCall.findAll(src).firstOrNull { m ->
                // reason = null forgets the row and keeps the data; MERGE_ROLLBACK removes only the copies a merge made on its own output
                // (BabApps #582 D6): the originals keep theirs, so nothing has to be carried first
                !Regex("""reason\s*=\s*null""").containsMatchIn(argsOf(src, m)) && !argsOf(src, m).contains("CascadeReason.MERGE_ROLLBACK")
            } ?: continue
            val before = src.substring(0, first.range.first)
            if (!Regex("""UserDataCarrier\s*\.\s*carry\s*\(|ForgottenRecordings\s*\.\s*park\s*\(""").containsMatchIn(before)) bad += path
        }
        assertEquals("Cascading with no carry or park before it: $bad", emptyList<String>(), bad)
    }

    @Test fun `the checker rejects a call with no reason and accepts the literal forms`() {
        val call = { text: String -> cascadingCall.find(text)!!.let { hasLiteralReason(argsOf(text, it)) } }
        assertEquals(false, call("RecordingCatalog.removeName(context, name)"))
        assertEquals(false, call("TranscriptCascade.deleteFor(ctx, names, reason)"))
        assertEquals(true, call("RecordingCatalog.removeName(context, name, CascadeReason.USER_DELETE)"))
        assertEquals(true, call("TranscriptCascade.deleteFor(ctx, listOf(a), CascadeReason.RETENTION_DELETE)"))
        assertEquals(true, call("RecordingCatalog.removeCopyByUri(context, uri.toUri(, CascadeReason.USER_DELETE), reason = null)"))
    }
}
