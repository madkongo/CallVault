package com.baba.callvault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * BabApps #426: every way the app unstars a recording must go through the clean-up check (`UnstarGuard`).
 *
 * The scan covers src/main and src/debug. Any file that reaches the favourites table or its DAO by any route
 * (`favouriteDao()`, `RecordingFavouriteDao`, the table name, `FavouriteRepository.remove/toggle`, however aliased,
 * method-referenced or used through `with`) must be on [allowed], each with a reason. A new user-facing unstar
 * route must call `UnstarGuard`; a new internal one must be added here on purpose.
 */
class UnstarGuardTest {

    private val roots: List<File> = listOf("src/main", "src/debug", "app/src/main", "app/src/debug")
        .map { File(it, "java/com/baba/callvault") }.filter { it.isDirectory }

    /** Files allowed to touch the favourites table or DAO, and why. */
    private val allowed = mapOf(
        "data/transcripts/FavouriteRepository.kt" to "defines the star reads and writes",
        "system/storage/UnstarGuard.kt" to "the checked entry point: asks first, then removes",
        "data/transcripts/db/RecordingFavouriteEntry.kt" to "defines the DAO and its one DELETE",
        "data/transcripts/db/RecordingRekeyDao.kt" to "renames a star when a recording is renamed (UPDATE/SELECT, no delete)",
        "data/transcripts/db/TranscriptDatabase.kt" to "declares the DAO and creates the table",
        "data/merge/MergeMetadata.kt" to "dissolving a merge removes the merge output's star, not a user unstar",
        "data/transcripts/TranscriptCascade.kt" to "the recording itself was deleted, so its star goes with it",
        "services/recording/aftercall/AfterCallEngagement.kt" to "read only (isFavourite)",
    )

    private val reach = Regex("""favouriteDao\s*\(|RecordingFavouriteDao|recording_favourites|FavouriteRepository\s*\.\s*(remove|toggle)\b|FavouriteRepository\s*::\s*(remove|toggle)|\bwith\s*\(\s*FavouriteRepository""")
    private val deleteQuery = Regex("""DELETE\s+FROM\s+`?recording_favourites""", RegexOption.IGNORE_CASE)

    private fun stripped(src: String) = src.replace(Regex("""/\*[\s\S]*?\*/"""), "").replace(Regex("""//[^\n]*"""), "")

    private fun files() = roots.flatMap { r -> r.walkTopDown().filter { it.isFile && it.extension == "kt" }.map { r to it }.toList() }

    @Test fun `the scan sees the main sources`() {
        assertTrue(roots.isNotEmpty())
        assertTrue(files().any { (r, f) -> f.relativeTo(r).path == "system/storage/UnstarGuard.kt" })
    }

    @Test fun `no file reaches the favourites table outside the allow-list`() {
        val offenders = files().filter { (_, f) -> reach.containsMatchIn(stripped(f.readText())) }
            .map { (r, f) -> f.relativeTo(r).path }.filter { it !in allowed }
        assertEquals("These files reach the stars without UnstarGuard: $offenders", emptyList<String>(), offenders)
    }

    @Test fun `exactly one DELETE query exists on the favourites table, in the DAO`() {
        val hits = files().filter { (_, f) -> deleteQuery.containsMatchIn(f.readText()) }.map { (r, f) -> f.relativeTo(r).path }
        assertEquals(listOf("data/transcripts/db/RecordingFavouriteEntry.kt"), hits)
        val dao = files().first { (r, f) -> f.relativeTo(r).path == "data/transcripts/db/RecordingFavouriteEntry.kt" }.second.readText()
        assertEquals(1, deleteQuery.findAll(dao).count())
    }

    @Test fun `every allow-list entry still exists and still reaches the stars`() {
        val present = files().filter { (_, f) -> reach.containsMatchIn(stripped(f.readText())) }.map { (r, f) -> f.relativeTo(r).path }.toSet()
        val stale = allowed.keys.filter { it !in present }
        assertEquals("Allow-list entries that no longer touch the stars (remove them): $stale", emptyList<String>(), stale)
    }

    @Test fun `the list screen uses the guard and never the repository`() {
        val (r, f) = files().first { (r, f) -> f.relativeTo(r).path == "ui/screens/HomeScreen.kt" }
        val home = stripped(f.readText())
        assertTrue("HomeScreen must call UnstarGuard", home.contains("UnstarGuard."))
        assertTrue(!Regex("""FavouriteRepository\s*\.\s*(toggle|remove)""").containsMatchIn(home))
    }
}
