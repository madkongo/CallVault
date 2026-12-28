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
        "data/transcripts/FavouriteRepository.kt" to "defines the star reads; its writes go through UserDataStore",
        "data/userdata/UserSidecar.kt" to "reads the star to write it into the sidecar, and ADDS a star a file holds that the database lacks (never a delete)",
        "data/userdata/UserSidecarBackfill.kt" to "read only (allFavourites): decides which dirty rows are written first",
        "data/userdata/UserDataReconciler.kt" to "adopts a star found in a sidecar (an add; never a delete), for a reinstall or a new phone",
        "data/userdata/UserDataStore.kt" to "the one door for a star or tag change: writes the DB, the ledger and the sidecar together (an unstar is only ever reached through UnstarGuard)",
        "system/storage/UnstarGuard.kt" to "the checked entry point: asks first, then removes",
        "data/transcripts/db/RecordingFavouriteEntry.kt" to "defines the DAO and its one DELETE",
        "data/transcripts/db/RecordingRekeyDao.kt" to "renames a star when a recording is renamed (UPDATE/SELECT, no delete)",
        "data/transcripts/db/TranscriptDatabase.kt" to "declares the DAO and creates the table",
        "data/userdata/UserDataCarrier.kt" to "moves, never drops: a star leaves a call only after every target holds it (proven by UserDataCarrierTest)",
        "data/transcripts/TranscriptCascade.kt" to "the recording itself was deleted, so its star goes with it",
        "services/recording/aftercall/AfterCallEngagement.kt" to "read only (isFavourite)",
        "data/transcripts/db/RecordingUserSyncEntry.kt" to "the sidecar ledger's backfill reads the star table to seed its rows (INSERT ... SELECT, never a delete)",
        "system/storage/RetentionSweepWorker.kt" to "read only (isFavourite): re-reads the marks under the delete lock before each delete (#690 D16)",
    )

    private val reach = Regex("""favouriteDao\s*\(|RecordingFavouriteDao|recording_favourites|FavouriteRepository\s*\.\s*(remove|toggle)\b|FavouriteRepository\s*::\s*(remove|toggle)|\bwith\s*\(\s*FavouriteRepository""")
    private val deleteQuery = Regex("""DELETE\s+FROM\s+`?recording_favourites""", RegexOption.IGNORE_CASE)

    /** Allowed entries that may only READ the stars; one of them calling a write fails the scan. */
    private val readOnly = setOf(
        "services/recording/aftercall/AfterCallEngagement.kt", "data/transcripts/db/RecordingRekeyDao.kt", "data/userdata/UserSidecarBackfill.kt",
        "system/storage/RetentionSweepWorker.kt",
    )

    private val readMethods = setOf("isFavourite", "observeIsFavourite", "observeAll", "allFavourites")

    /** Violations of the read-only promise in [src]: any write, any alias of the DAO, any DELETE. */
    internal fun readOnlyViolations(src: String): List<String> {
        val out = mutableListOf<String>()
        if (Regex("""FavouriteRepository\s*\.\s*(remove|toggle|add)\b""").containsMatchIn(src)) out += "writes through FavouriteRepository"
        if (deleteQuery.containsMatchIn(src)) out += "a DELETE on the favourites table"
        // Every use of the DAO must be an immediate call of a read method: no alias, no `with`, no write.
        for (m in Regex("""favouriteDao\s*\(\s*\)(\s*\.\s*(\w+))?""").findAll(src)) {
            val method = m.groupValues[2]
            if (method.isEmpty()) out += "keeps the DAO in a variable or scope"
            else if (method !in readMethods) out += "calls $method"
        }
        return out
    }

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

    @Test fun `read-only entries stay read-only`() {
        val bad = files().filter { (r, f) -> f.relativeTo(r).path in readOnly }
            .flatMap { (r, f) -> readOnlyViolations(stripped(f.readText())).map { "${f.relativeTo(r).path}: $it" } }
        assertEquals(emptyList<String>(), bad)
    }

    @Test fun `a read-only file calling a write is caught`() {
        assertTrue(readOnlyViolations("db.favouriteDao().deleteFor(n)").isNotEmpty())
        assertTrue(readOnlyViolations("db.favouriteDao().add(n)").isNotEmpty())
        assertTrue(readOnlyViolations("FavouriteRepository.remove(c, n)").isNotEmpty())
        assertTrue(readOnlyViolations("FavouriteRepository.toggle(c, n, true)").isNotEmpty())
        assertTrue(readOnlyViolations("val dao = db.favouriteDao()\ndao.deleteFor(n)").isNotEmpty())
        assertTrue(readOnlyViolations("with(db.favouriteDao()) { deleteFor(n) }").isNotEmpty())
        assertTrue(readOnlyViolations("""@Query("DELETE FROM recording_favourites") fun x()""").isNotEmpty())
    }

    @Test fun `a read-only file that only reads is accepted`() {
        assertTrue(readOnlyViolations("db.favouriteDao().isFavourite(n)").isEmpty())
        assertTrue(readOnlyViolations("TranscriptDatabase.get(c).favouriteDao().observeAll()").isEmpty())
    }

    // #690 D23: a tag is a mark that keeps a call from auto-delete, so every tag REMOVAL goes through the guard too.

    /** Files allowed to remove a tag, and why. A new user-facing removal must go through UnstarGuard (MarkRemoval). */
    private val tagRemovalAllowed = mapOf(
        "system/storage/MarkRemoval.kt" to "the guard's removal step, run only after the ask (or a SAFE verdict)",
        "data/transcripts/TagRepository.kt" to "defines the removals; reached from MarkRemoval only",
        "data/userdata/UserDataStore.kt" to "the one door for a tag change: DB, ledger and sidecar together",
        "data/transcripts/db/RecordingTagEntry.kt" to "defines the DAO and its DELETE queries",
    )

    private val tagRemoval = Regex(
        """TagRepository\s*(\.|::)\s*(remove|removeFromMany|deleteEverywhere)\b|UserDataStore\s*(\.|::)\s*(removeTag\w*|deleteTagEverywhere)\b""" +
            """|tagDao\s*\(\s*\)\s*\.\s*(remove|deleteEverywhere)\b|DELETE\s+FROM\s+`?recording_tags`?\s+WHERE\s+tag\b|\bwith\s*\(\s*TagRepository""",
        RegexOption.IGNORE_CASE,
    )

    internal fun removesTags(src: String): Boolean = tagRemoval.containsMatchIn(stripped(src))

    @Test fun `no file removes a tag outside the allow-list`() {
        val offenders = files().filter { (_, f) -> removesTags(f.readText()) }.map { (r, f) -> f.relativeTo(r).path }.filter { it !in tagRemovalAllowed }
        assertEquals("These files remove tags without UnstarGuard: $offenders", emptyList<String>(), offenders)
    }

    @Test fun `every tag-removal allow-list entry still removes tags`() {
        val present = files().filter { (_, f) -> removesTags(f.readText()) }.map { (r, f) -> f.relativeTo(r).path }.toSet()
        assertEquals(emptyList<String>(), tagRemovalAllowed.keys.filter { it !in present })
    }

    @Test fun `the tag-removal scan catches every route`() {
        assertTrue(removesTags("TagRepository.remove(c, n, t)"))
        assertTrue(removesTags("TagRepository.removeFromMany(c, names, t)"))
        assertTrue(removesTags("TagRepository.deleteEverywhere(c, t)"))
        assertTrue(removesTags("val f = TagRepository::deleteEverywhere"))
        assertTrue(removesTags("UserDataStore.removeTagFromMany(c, names, t)"))
        assertTrue(removesTags("db.tagDao().remove(n, t)"))
        assertTrue(removesTags("""@Query("DELETE FROM recording_tags WHERE tag = :tag")"""))
        assertTrue(!removesTags("TagRepository.add(c, n, t)"))
        assertTrue(!removesTags("// TagRepository.remove(c, n, t)"))
    }

    @Test fun `the screens remove tags through the guard`() {
        val home = stripped(files().first { (r, f) -> f.relativeTo(r).path == "ui/screens/HomeScreen.kt" }.second.readText())
        assertTrue(home.contains("CollectionWrites.removeTag(") && home.contains("CollectionWrites.deleteCollection("))
        val shell = stripped(files().first { (r, f) -> f.relativeTo(r).path == "ui/screens/CollectionShell.kt" }.second.readText())
        assertTrue(shell.contains("UnstarGuard.removeTag(") && shell.contains("UnstarGuard.removeFromCollection(") && shell.contains("UnstarGuard.deleteCollection("))
    }
}
