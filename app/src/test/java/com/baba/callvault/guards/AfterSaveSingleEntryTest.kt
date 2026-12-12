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
class AfterSaveSingleEntryTest {

    // ---- AfterSaveSingleEntry ----------------------------------------------------------------------------------------

    /** The normal call-end path stays where it is until G15 folds it (appendix B); this tree's call-end tails live in these three. */
    private val afterSaveAllowed = setOf(
        "system/storage/SavedCallSteps.kt", "services/recording/aftercall/AfterCallDecision.kt",
        "services/recording/RecordingForegroundService.kt", "services/recording/VoipRecordingCoordinator.kt",
    )

    internal fun afterSaveViolation(path: String, src: String): Boolean {
        val code = GuardKit.clean(src).code
        return path !in afterSaveAllowed && code.contains("StorageRouter.route(") && Regex("""TranscriptionScheduler\.transcribe\w*\(""").containsMatchIn(code)
    }

    @Test
    fun `AfterSaveSingleEntry - no third after-save tail in the main sources`() {
        assertEquals(emptyList<String>(), GuardKit.mainSources().filter { (p, s) -> afterSaveViolation(p, s) }.map { it.first })
    }

    @Test
    fun `AfterSaveSingleEntry - a fixture with both calls trips it`() {
        val tail = "fun after() { StorageRouter.route(c, u, n, m); TranscriptionScheduler.transcribeAfterCallIfEnabled(c, n) }"
        assertTrue(afterSaveViolation("system/storage/WaitingRecordingsWorker.kt", tail))
    }
}
