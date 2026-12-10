/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G11-A2 wiring, by source scan (the pieces a JVM test cannot reach through the real start-up or the composition):
 * - the app installs the real stamp reader and runs the text-delete start step;
 * - no app code asks for a transcription except through `TranscriptionScheduler.requestNow`, which reads the delete sequence
 *   at the request (a bare `runNow` call would carry none, which is 0, and wrongly block after any recent delete);
 * - every library text delete goes through [LibraryTextDeleter]; the old per-row deletes are gone.
 * Each rule has a sample that must trip it.
 */
class TextDeleteWiringTest {

    private val main = File("src/main/java")

    private fun sources(): Map<String, String> = main.walk().filter { it.isFile && it.extension == "kt" }
        .associate { it.relativeTo(main).path.replace('\\', '/') to it.readText() }

    private val bareRunNow = Regex("""\bTranscriptionScheduler\s*\.\s*runNow\s*\(""")
    private val oldDeletes = Regex("""\bdeleteTexts\s*\(|\bTranscriptRepository\s*\.\s*(?:delete|deleteRows|deleteSummary|deleteSummaryRows)\s*\(""")

    @Test
    fun `the app installs the Room stamp reader and the start step`() {
        val app = File(main, "com/baba/callvault/CallVaultApplication.kt").readText()
        assertTrue(Regex("""DeleteStamps\.reader\s*=\s*com\.baba\.callvault\.transcription\.DeleteStamps\.RoomReader""").containsMatchIn(app))
        assertTrue(app.contains("LibraryTextDeleter.atAppStart(applicationContext)"))
    }

    @Test
    fun `no app code asks for a transcription without reading the delete sequence`() {
        val found = sources().filter { (path, src) -> !path.endsWith("transcription/TranscriptionScheduler.kt") && bareRunNow.containsMatchIn(src) }.keys
        assertEquals(emptySet<String>(), found)
        assertTrue(bareRunNow.containsMatchIn("TranscriptionScheduler.runNow(context, name, userRequested = true)"))
    }

    @Test
    fun `the Transcribe tap runs on the process scope, never the screen's (review r1 L1)`() {
        val home = File(main, "com/baba/callvault/ui/screens/HomeScreen.kt").readText()
        val onScreen = Regex("""transcriptScope\.launch\s*\{\s*TranscriptRepository\.retry""")
        assertTrue(!onScreen.containsMatchIn(home))
        assertTrue(Regex("""launchDurable\([^)]*Kind\.TRANSCRIBE\)\s*\{\s*TranscriptRepository\.retry""").containsMatchIn(home))
        assertTrue(onScreen.containsMatchIn("transcriptScope.launch { TranscriptRepository.retry(context, displayName, language) }"))
    }

    @Test
    fun `every library text delete goes through LibraryTextDeleter`() {
        val found = sources().filter { (_, src) -> oldDeletes.containsMatchIn(src) }.keys
        assertEquals(emptySet<String>(), found)
        val home = File(main, "com/baba/callvault/ui/screens/HomeScreen.kt").readText()
        // Transcript, summary, bulk text, and #539 T4: a "Transcribe only" import's playback trash goes to the text trash.
        assertEquals(4, Regex("""LibraryTextDeleter\.delete\(""").findAll(home).count())
        assertTrue(oldDeletes.containsMatchIn("HomeUserWrites.deleteTexts(context, picked, page)"))
    }
}
