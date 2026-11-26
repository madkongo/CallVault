package com.baba.callvault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * BabApps #426: every way the app unstars a recording must go through the clean-up check. The unchecked removal
 * ([com.baba.callvault.data.transcripts.FavouriteRepository.remove] / `toggle`) may be called only from the files
 * listed below; a new unstar button that calls it directly fails here, and the author must route it through
 * `UnstarGuard` (which asks first) or justify a new allowed file in the list.
 */
class UnstarGuardTest {

    private val root: File = listOf(File("src/main/java/com/baba/callvault"), File("app/src/main/java/com/baba/callvault"))
        .first { it.isDirectory }

    /** Files allowed to remove a star without asking, with why. */
    private val allowed = setOf(
        "data/transcripts/FavouriteRepository.kt", // defines them
        "system/storage/UnstarGuard.kt",           // the checked entry point: asks first, then removes
    )

    private val unchecked = Regex("""FavouriteRepository\s*\.\s*(remove|toggle)\s*\(|favouriteDao\(\)\s*\.\s*deleteFor\s*\(""")

    private fun stripped(src: String) = src.replace(Regex("""/\*[\s\S]*?\*/"""), "").replace(Regex("""//[^\n]*"""), "")

    @Test fun `no unstar bypasses the clean-up check`() {
        val offenders = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { unchecked.containsMatchIn(stripped(it.readText())) }
            .map { it.relativeTo(root).path }
            // Merge cleanup removes a star only for a merge output being dissolved, not a user unstar.
            .filter { it !in allowed && it != "data/merge/MergeMetadata.kt" }
            .toList()
        assertEquals("These files unstar without UnstarGuard: $offenders", emptyList<String>(), offenders)
    }

    @Test fun `the guard file exists and the list screen uses it`() {
        assertTrue(File(root, "system/storage/UnstarGuard.kt").isFile)
        val home = stripped(File(root, "ui/screens/HomeScreen.kt").readText())
        assertTrue("HomeScreen must call UnstarGuard", home.contains("UnstarGuard."))
        assertTrue("HomeScreen must not call FavouriteRepository.toggle directly", !Regex("""FavouriteRepository\.toggle""").containsMatchIn(home))
    }
}
