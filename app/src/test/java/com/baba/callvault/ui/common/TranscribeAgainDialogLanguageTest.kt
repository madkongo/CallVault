/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import com.baba.callvault.testing.SourceBlock
import com.baba.callvault.transcription.TranscriptionLanguageChoice
import com.baba.callvault.transcription.cloud.TranscriptionService
import com.baba.callvault.transcription.model.TranscriptionModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G10 §11 Small (F) `TranscribeAgainDialogLanguageTest` (§7.3, #306): the Transcribe-again picker lists what the CHOSEN engine can
 * decode (`isCloud = service.isCloud`, the stored model id), and a selection the new engine cannot decode moves to the setting's
 * language when that is offered, else to Detect automatically. Cantonese is the one gap: the small model cannot decode it.
 */
class TranscribeAgainDialogLanguageTest {

    private val small = TranscriptionModel.SMALL_Q5_1.id
    private val large = TranscriptionModel.LARGE_V3_TURBO_Q8_0.id
    private val auto = TranscriptionLanguageChoice.AUTO

    @Test
    fun `a pick the chosen engine can decode is kept`() {
        assertEquals("yue", TranscribeAgainLanguage.forService("yue", null, TranscriptionService.GROQ, small))
        assertEquals("yue", TranscribeAgainLanguage.forService("yue", null, TranscriptionService.ON_DEVICE, large))
        assertEquals("he", TranscribeAgainLanguage.forService("he", "en", TranscriptionService.ON_DEVICE, small))
        assertEquals(auto, TranscribeAgainLanguage.forService(auto, "he", TranscriptionService.ON_DEVICE, small))
    }

    @Test
    fun `an invalid pick moves to the setting's language when that is offered`() {
        assertEquals("he", TranscribeAgainLanguage.forService("yue", "he", TranscriptionService.ON_DEVICE, small))
    }

    @Test
    fun `an invalid pick with no usable setting moves to Detect automatically`() {
        assertEquals(auto, TranscribeAgainLanguage.forService("yue", null, TranscriptionService.ON_DEVICE, small))
        assertEquals("the setting itself is the invalid language", auto, TranscribeAgainLanguage.forService("yue", "yue", TranscriptionService.ON_DEVICE, small))
        assertEquals("a key this build does not offer", auto, TranscribeAgainLanguage.forService("xx", "xx", TranscriptionService.GROQ, small))
    }

    @Test
    fun `with TinyASR a pick whose file is not on the phone moves to the setting's language`() {
        val tiny = TranscriptionModel.TINYASR_HE.id
        assertEquals("he", TranscribeAgainLanguage.forService("fr", "he", TranscriptionService.ON_DEVICE, tiny, setOf(tiny)))
        val both = setOf(tiny, TranscriptionModel.TINYASR_FR_DE.id)
        assertEquals("fr", TranscribeAgainLanguage.forService("fr", "he", TranscriptionService.ON_DEVICE, tiny, both))
    }

    @Test
    fun `with TinyASR, auto-detect picked for a cloud does not stay when this phone has no whisper model`() {
        val tiny = TranscriptionModel.TINYASR_HE.id
        assertEquals("he", TranscribeAgainLanguage.forService(auto, "he", TranscriptionService.ON_DEVICE, tiny, setOf(tiny)))
        assertEquals(auto, TranscribeAgainLanguage.forService(auto, "he", TranscriptionService.ON_DEVICE, tiny, setOf(tiny, large)))
        assertEquals(auto, TranscribeAgainLanguage.forService(auto, "he", TranscriptionService.GROQ, tiny, setOf(tiny)))
    }

    @Test
    fun `the dialog's picker follows the chosen service and the stored model`() {
        val dialog = SourceBlock.after("ui/common/TranscribeAgainDialog.kt", Regex("""fun TranscribeAgainDialog\("""))
        assertTrue("the picker is not told the chosen engine: $dialog", Regex("""isCloud\s*=\s*service\.isCloud""").containsMatchIn(dialog))
        assertTrue("the picker is not told the stored model id", Regex("""modelId\s*=\s*modelId""").containsMatchIn(dialog))
        assertTrue("a service change does not move the selection", dialog.contains("TranscribeAgainLanguage.forService("))
    }

    @Test
    fun `the stored model id is read off the main thread (G10-F r2 G-L4)`() {
        val dialog = SourceBlock.after("ui/common/TranscribeAgainDialog.kt", Regex("""fun TranscribeAgainDialog\("""))
        val read = SourceBlock.after(dialog, Regex("""produceState<String\?>\("""), "the model-id read")
        assertTrue("the model id is not read on IO: $read", read.contains("Dispatchers.IO") && read.contains("getTranscriptionModelId()"))
        assertTrue("the model id is still read in a remember on the main thread", Regex("""remember\([^)]*\)\s*\{[^}]*getTranscriptionModelId""").find(dialog) == null)
    }
}
