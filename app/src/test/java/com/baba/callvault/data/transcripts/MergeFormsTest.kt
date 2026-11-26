package com.baba.callvault.data.transcripts

import com.baba.callvault.data.transcripts.db.TranscriptSearchHit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlin.coroutines.cancellation.CancellationException
import org.junit.Test

class MergeFormsTest {
    private fun hit(name: String, at: Long) = TranscriptSearchHit(name, at, "text of $name")

    @Test
    fun aRecordingFoundByTwoFormsAppearsOnceAtItsEarliestMatch() {
        val merged = TranscriptRepository.mergeForms(listOf(listOf(hit("a", 9_000), hit("b", 1_000)), listOf(hit("a", 2_000), hit("c", 5_000))))

        assertEquals(listOf("a" to 2_000L, "b" to 1_000L, "c" to 5_000L), merged.map { it.displayName to it.startMs })
    }

    @Test
    fun theOrderIsTheOrderOfFirstAppearance() {
        val merged = TranscriptRepository.mergeForms(listOf(listOf(hit("z", 1)), listOf(hit("a", 1)), listOf(hit("z", 0))))

        assertEquals(listOf("z", "a"), merged.map { it.displayName })
    }

    @Test
    fun noFormsGiveNoRows() {
        assertEquals(emptyList<TranscriptSearchHit>(), TranscriptRepository.mergeForms(emptyList()))
    }

    @Test
    fun oneFormThatThrowsDoesNotDiscardTheOtherFormsRows() = runBlocking {
        val rows = TranscriptRepository.searchForms("transcripts", listOf("a", "boom", "c")) { expression ->
            if (expression == "boom") throw IllegalStateException("fts syntax error") else listOf(hit(expression, 1))
        }

        assertEquals(listOf("a", "c"), rows.map { it.displayName })
    }

    @Test
    fun aCancelPropagatesInsteadOfBeingSwallowed() {
        var secondRan = false
        val outcome = runCatching {
            runBlocking {
                TranscriptRepository.searchForms("transcripts", listOf("a", "b")) { expression ->
                    if (expression == "a") throw CancellationException("cancelled")
                    secondRan = true
                    emptyList()
                }
            }
        }

        assertTrue(outcome.exceptionOrNull() is CancellationException)
        assertFalse("a cancelled search must stop, not go on to the next form", secondRan)
    }

    @Test
    fun allFormsFailingGivesNoRowsNotACrash() = runBlocking {
        val rows = TranscriptRepository.searchForms("notes", listOf("x", "y")) { throw IllegalArgumentException("bad") }

        assertEquals(emptyList<TranscriptSearchHit>(), rows)
    }
}
