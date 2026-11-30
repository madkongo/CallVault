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
 * G09-A F2 (design 3.5 r5, carry MED 1): the distribution freeze is checked PER CALL SITE. Every place that sends a call out of
 * the phone (Drive copy, transcription, summaries, share-out) or deletes on its own (the Storage Access Framework, the plain
 * `File.delete`, `DocumentsContract.deleteDocument`, the recordings deleter, a merge) must sit in a function that reads the
 * freeze (`FreezeGate.holds` or `DistributionFreeze.active`), or carry a row in `guard-sites/FreezeConsumers.tsv` with the written
 * reason it needs none: a user's own tap, our own scratch file, the same run already gated by the caller. The row key is the
 * file, the sink and the function, so moving a line never matters but a NEW site, in a new function, always does.
 */
class DistributionFreezeConsumersTest {

    private val sinks: Map<String, Regex> = linkedMapOf(
        "DriveCopyClient" to Regex("""\bDriveCopyClient\("""),
        "TranscriptionEngineChoice.choose" to Regex("""TranscriptionEngineChoice\.choose\("""),
        "TranscriptionRunner" to Regex("""\bTranscriptionRunner\("""),
        "CloudTranscriber" to Regex("""\bCloudTranscriber\("""),
        "SummaryRunner" to Regex("""\bSummaryRunner\("""),
        "ACTION_SEND" to Regex("""\bACTION_SEND(_MULTIPLE)?\b"""),
        "SafHelper.deleteDocument" to Regex("""SafHelper\.deleteDocument\("""),
        "DocumentsContract.deleteDocument" to Regex("""DocumentsContract\.deleteDocument\("""),
        "ContentResolver.delete" to Regex("""\b(contentResolver|resolver)\.delete\("""),
        "File.delete" to Regex("""\.delete\(\)"""),
        "RecordingDeleter.delete" to Regex("""RecordingDeleter\.(deleteRecordings|deleteCopies)\("""),
        "MergeService.merge" to Regex("""MergeService\.merge\("""),
    )

    private val checks = listOf("FreezeGate.holds(", "DistributionFreeze.active(")

    /** Every sink call that sits in a function without a freeze check: its row key and where it is. */
    internal fun unchecked(sources: List<Pair<String, String>>): List<Pair<String, String>> = sources.flatMap { (file, text) ->
        val cl = GuardKit.clean(text)
        val fns = GuardKit.functions(cl)
        sinks.flatMap { (sink, regex) ->
            regex.findAll(cl.masked).mapNotNull { m ->
                val fn = fns.filter { m.range.first in it.bodyStart..it.bodyEnd }.minByOrNull { it.bodyEnd - it.bodyStart }
                val body = fn?.let { cl.code.substring(it.bodyStart, it.bodyEnd + 1) }.orEmpty()
                if (checks.any { it in body }) null
                else "$file\t$sink\t${fn?.name ?: "<none>"}" to "$file:${cl.lineOf(m.range.first)} $sink in ${fn?.name ?: "<no function>"}"
            }.toList()
        }
    }

    @Test
    fun everySinkCallIsUnderAFreezeCheckOrCarriesAReason() {
        val sources = GuardKit.mainSources()
        assertTrue("the scan found almost no main sources (${sources.size})", sources.size > 500)
        val found = unchecked(sources)
        SiteRows.check(
            "FreezeConsumers", CEILING, found, { it.length >= 10 }, "a reason (at least 10 characters), e.g. \"the user's own delete tap\"",
            "G09-A F2: a call that leaves the phone, or an automatic delete, must read FreezeGate.holds / DistributionFreeze.active in its " +
                "function. Add the check, or list the site with the reason it needs none.",
        )
    }

    @Test
    fun theScanSeesAnUncheckedSinkAndAcceptsACheckedOne() {
        val bare = "class A { fun send(f: java.io.File) { f.delete() } }"
        val gated = "class A { fun send(f: java.io.File) { if (FreezeGate.holds(c, X)) return; f.delete() } }"
        val active = "class A { fun send(f: java.io.File) { if (DistributionFreeze.active(c)) return; SafHelper.deleteDocument(c, u) } }"
        val doc = "class A { fun purge(c: Context, u: Uri) { DocumentsContract.deleteDocument(c.contentResolver, u) } }"
        assertEquals(listOf("A.kt\tFile.delete\tsend"), unchecked(listOf("A.kt" to bare)).map { it.first })
        assertEquals(emptyList<String>(), unchecked(listOf("A.kt" to gated)).map { it.first })
        assertEquals(emptyList<String>(), unchecked(listOf("A.kt" to active)).map { it.first })
        assertEquals(listOf("A.kt\tDocumentsContract.deleteDocument\tpurge"), unchecked(listOf("A.kt" to doc)).map { it.first })
    }

    private companion object {
        /** EQUALS the row count of FreezeConsumers.tsv. */
        const val CEILING = 178
    }
}
