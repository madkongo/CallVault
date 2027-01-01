/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.transcription

import com.baba.callvault.R
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.transcription.TinyAsrLanguage.Chooser
import com.baba.callvault.transcription.TinyAsrLanguage.Found
import com.baba.callvault.transcription.TinyAsrLanguage.Guess
import com.baba.callvault.transcription.TinyAsrLanguage.Missing
import com.baba.callvault.transcription.TinyAsrLanguage.NoSpeech
import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.ui.screens.failureCauseLabelOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Detect automatically" with TinyASR: what is believed, what is asked again, and what the user is told. */
class TinyAsrLanguageTest {

    private val english = TranscriptionModel.TINYASR_EN_RU_UK
    private val hebrew = TranscriptionModel.TINYASR_HE

    /** Each piece of the call is what the detector hears in it, among all languages and then among the downloaded ones. */
    private class Piece(val all: Guess?, val downloaded: Guess? = null)

    private fun chooser(vararg installed: TranscriptionModel) = Chooser<Piece>(installed.toList()) { piece, candidates ->
        if (candidates.size == TranscriptionLanguageChoice.SUPPORTED.size) piece.all
        else piece.downloaded.also { assertEquals(installed.flatMap { model -> model.tinyAsrLanguages!! }, candidates) }
    }

    private fun Chooser<Piece>.after(vararg pieces: Piece) = apply { pieces.forEach { if (!isSettled) offer(it) } }

    @Test
    fun `a clear language runs on its own file`() {
        val chooser = chooser(english, hebrew).after(Piece(Guess("he", 0.97f)))
        assertTrue(chooser.isSettled)
        assertEquals(Found("he", hebrew), chooser.choice())
    }

    @Test
    fun `a clear language that is not downloaded is named, never written as another`() {
        assertEquals(Missing("fr"), chooser(english).after(Piece(Guess("fr", 0.9f), Guess("en", 1f))).choice())
    }

    @Test
    fun `an unsure answer that is not downloaded is asked again among those that are`() {
        assertEquals(Found("ru", english), chooser(english).after(Piece(Guess("pl", 0.4f), Guess("ru", 0.8f))).choice())
        assertEquals(Missing("pl"), chooser(english).after(Piece(Guess("pl", 0.4f), null)).choice())
    }

    @Test
    fun `ringing before the call is passed over, and no speech at all is said so`() {
        val chooser = chooser(english).after(Piece(null), Piece(null), Piece(null), Piece(null))
        assertFalse("silence must not end the search", chooser.isSettled)
        assertEquals(NoSpeech, chooser.choice())
        assertEquals(Found("en", english), chooser.after(Piece(Guess("en", 0.9f))).choice())
    }

    @Test
    fun `an unclear start is heard further, and the best answer wins`() {
        val chooser = chooser(english, hebrew).after(Piece(Guess("he", 0.5f)))
        assertFalse(chooser.isSettled)
        chooser.after(Piece(Guess("en", 0.6f)), Piece(Guess("he", 0.55f)))
        assertTrue("three unsure answers are enough", chooser.isSettled)
        assertEquals(Found("en", english), chooser.choice())
    }

    @Test
    fun `the detector's answer is read, and anything else is no answer`() {
        assertEquals(Guess("he", 0.973f), TinyAsrLanguage.parse("he 973"))
        listOf("", "he", "he x", "he 1 2").forEach { assertNull(it, TinyAsrLanguage.parse(it)) }
    }

    @Test
    fun `the row of a call in a language that is not downloaded names it`() {
        val cause = TinyAsrLanguage.NotDownloadedException("fr").message
        assertEquals("fr", TinyAsrLanguage.languageOfCause(cause))
        assertEquals(R.string.transcript_failed_language_missing, failureCauseLabelOf(TranscriptEntry("a.ogg", TranscriptState.FAILED, errorMessage = cause)))
        listOf(null, "decode failed", "cv:language:", "cv:language:xx").forEach { assertNull(it, TinyAsrLanguage.languageOfCause(it)) }
    }

    @Test
    fun `the given file's neighbour is opened`() {
        assertEquals("/m/${hebrew.fileName}", TinyAsrLanguage.pathOf(hebrew, "/m/${english.fileName}"))
    }
}
