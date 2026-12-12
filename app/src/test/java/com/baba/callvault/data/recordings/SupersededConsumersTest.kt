/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G02-E2 round 2, E2-1, made mechanical: every main source that reads the whole catalog or the recordings list either goes through the
 * ONE shared predicate ([SupersededOriginals]) or is listed here with the reason it must see a superseded original. A new consumer
 * fails this test until it decides.
 */
class SupersededConsumersTest {
    private val readers = Regex("""RecordingCatalog\.all(OrNull)?\(|RecordingsRepository\.listRecordings\(""")

    /** File (relative to the main source root) -> why it may see a superseded original. */
    private val exempt = mapOf(
        "data/recordings/DeviceFolderRescan.kt" to "must know every catalogued file so it never re-adds the original; its offers go through ForgottenRecordings, which applies the predicate",
        "data/recordings/DriveCatalogRepair.kt" to "keeps copy URIs true to what exists; no per-name action on user data",
        "data/recordings/DrivePresencePass.kt" to "keeps Drive copy URIs true to what exists (G16-B); a superseded original's Drive copy is checked like any other, its data parked, never cascaded",
        "system/storage/FileOwnership.kt" to "T5 (G16-C): who wrote each catalogued file; a superseded original is kept out of the sweep by its own skip, and an extra name here only means a file is known",
        "data/recordings/DurationBackfill.kt" to "reads a file's length only (G16-B); nothing is shown, moved or deleted",
        "data/recordings/UntrackedRecordings.kt" to "decides what is NOT catalogued: the original must count as catalogued",
        "services/recording/VoipRecordingCoordinator.kt" to "call-path not-ready check: the original counts as a recording of its call (no false miss); nothing new on the call path",
        "system/storage/UnstarGuard.kt" to "star safety: a superseded original holds no star after the move",
        "transcription/TranscriptionRunner.kt" to "URI lookup for a name the queue already chose",
        "transcription/TranscriptionHolds.kt" to "BabApps #576: drops a held run only when its name is absent from the catalog; a superseded original is still catalogued, so it is kept (never dropped)",
        "transcription/TranscriptionWorker.kt" to "URI lookup for a name the queue already chose",
        "system/storage/repair/ReferenceConfig.kt" to "candidates need a known length; a cut-off original has none",
        "services/recording/aftercall/AfterCallTimeoutDrive.kt" to "S9 (BabApps #548): asks whether this phone wrote a Drive file, by the catalog origin of its name; a superseded original is still this phone's own file; it deletes nothing from the answer",
        "ui/viewmodels/HomeViewModel.kt" to "reads listRecordings, which applies the predicate (visibleRows)",
    )

    @Test
    fun `every catalog consumer applies the shared superseded predicate or says why not`() {
        val root = File("src/main/java/com/baba/callvault")
        val offenders = root.walk().filter { it.isFile && it.extension == "kt" }.mapNotNull { f ->
            val rel = f.relativeTo(root).path
            val text = f.readText()
            if (!readers.containsMatchIn(text) || rel in exempt) return@mapNotNull null
            if (text.contains("SupersededOriginals")) null else rel
        }.toList()
        assertTrue("these read the catalog without SupersededOriginals and without an exemption: $offenders", offenders.isEmpty())
    }

    @Test
    fun `every exemption still reads the catalog, so the list cannot rot`() {
        val root = File("src/main/java/com/baba/callvault")
        val stale = exempt.keys.filter { rel -> File(root, rel).let { !it.isFile || !readers.containsMatchIn(it.readText()) } }
        assertTrue("exemptions that no longer read the catalog: $stale", stale.isEmpty())
    }
}
