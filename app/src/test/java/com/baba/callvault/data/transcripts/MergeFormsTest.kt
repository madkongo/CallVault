package com.baba.callvault.data.transcripts

import com.baba.callvault.data.transcripts.db.TranscriptSearchHit
import org.junit.Assert.assertEquals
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
}
