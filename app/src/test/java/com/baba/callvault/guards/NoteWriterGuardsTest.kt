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
class NoteWriterGuardsTest {

    // ---- NoDurableOnCallPaths ----------------------------------------------------------------------------------------

    private val durableAllowed = setOf(
        "system/storage/WaitingPublisher.kt", "system/storage/WaitingRecordingsWorker.kt", "system/storage/CutOffRescueWorker.kt",
        "system/storage/WaitingRecovery.kt", "system/storage/StagingLeftoverSweep.kt",
        // The call watch's adoption (design 2026-12-10 §5.7): its own background thread after the call, never the stop path.
        "services/recording/callwatch/CallWatchAdoption.kt",
        "system/storage/repair/RepairState.kt", "system/storage/repair/CutOffRepairWorker.kt", "system/storage/repair/UnfinishedRecordings.kt", "system/storage/repair/RepairFolder.kt", "system/storage/repair/OriginalRepairRunner.kt",
    )

    private val noteWriteCall = Regex("""(\bStagingNote\.writeAtomically|(?<![.\w])writeAtomically(?=\s*\((?:noteFile|file|StagingNote))|\bWaitingNote\.write|WaitingNoteStore\.update|WaitingNoteStore\.updateFields)\s*\(""")

    internal fun durableViolations(path: String, src: String): List<String> {
        val code = GuardKit.clean(src).code
        val out = ArrayList<String>()
        if (path !in durableAllowed && Regex("""durable\s*=\s*true""").containsMatchIn(code)) out += "$path: literal durable = true"
        // Definitions are allowed to declare the parameter; every CALL outside the definitions names it.
        if (!path.endsWith("StagingNote.kt") && !path.endsWith("WaitingNoteStore.kt")) {
            noteWriteCall.findAll(code).forEach { m ->
                if (code.substring(0, m.range.first).trimEnd().endsWith("fun")) return@forEach
                val args = argsOf(code, m.range.last)
                if (!args.contains("durable")) out += "$path: ${m.value} without durable"
            }
        }
        return out
    }

    private fun argsOf(code: String, open: Int): String {
        var depth = 0
        for (i in open until code.length) {
            when (code[i]) { '(' -> depth++; ')' -> { depth--; if (depth == 0) return code.substring(open, i + 1) } }
        }
        return code.substring(open)
    }

    @Test
    fun `NoDurableOnCallPaths - the main sources are clean`() {
        val found = GuardKit.mainSources().flatMap { (path, src) -> durableViolations(path, src) }
        assertEquals(emptyList<String>(), found)
    }

    @Test
    fun `NoDurableOnCallPaths - fixtures from the call paths trip it`() {
        val endFixture = "fun x() { WaitingRecordings.end(ctx, f, n, m, k); WaitingNoteStore.update(f, durable = true) { it } }"
        assertTrue(durableViolations("services/recording/AudioRecordingEngine.kt", endFixture).isNotEmpty())
        val healFixture = "fun heal() { WaitingNote.write(file, note) }"
        assertTrue(durableViolations("services/recording/MicOpAutoHeal.kt", healFixture).isNotEmpty())
        val startFixture = "fun createAudioFile() { StagingNote.writeAtomically(noteFile, text) }"
        assertTrue(durableViolations("system/storage/SafHelper.kt", startFixture).isNotEmpty())
        assertTrue(durableViolations("system/storage/WaitingPublisher.kt", "fun w() { WaitingNoteStore.update(f, durable = true) { it } }").isEmpty())
    }

    // ---- WaitingNoteWriter ---------------------------------------------------------------------------------------------

    private val rawNoteWrite = Regex("""StagingNote\.fileFor\([^)]*\)[\s\S]{0,80}?\.(writeText|writeBytes)\(""")

    internal fun noteWriterViolations(path: String, src: String): List<String> =
        if (path.endsWith("system/storage/StagingNote.kt")) emptyList()
        else rawNoteWrite.findAll(GuardKit.clean(src).code).map { "$path: ${it.value.take(60)}" }.toList()

    @Test
    fun `WaitingNoteWriter - the main sources are clean`() {
        assertEquals(emptyList<String>(), GuardKit.mainSources().flatMap { (p, s) -> noteWriterViolations(p, s) })
    }

    @Test
    fun `WaitingNoteWriter - the old truncate-then-write line trips it`() {
        val old = "fun write(recording: File, note: WaitingNote) = StagingNote.fileFor(recording).writeText(note.encode())"
        assertTrue(noteWriterViolations("system/storage/WaitingPolicy.kt", old).isNotEmpty())
    }
}
