/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.transcription.model

import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.transcription.TranscriptionLanguageChoice
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** TinyASR in the catalogue: which file runs for which language, who starts on it, and who is left alone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TinyAsrModelTest {

    @get:Rule val folder = TemporaryFolder()

    private val packs = TranscriptionModel.entries.filter { it.isTinyAsr }
    private val tiny = TranscriptionModel.TINYASR_EN_RU_UK.id
    private val whisper = TranscriptionModel.DEFAULT.id

    @Test
    fun `every language the app offers is in exactly one file`() {
        TranscriptionLanguageChoice.SUPPORTED.forEach { language ->
            assertEquals(language, 1, packs.count { language in it.tinyAsrLanguages!! })
        }
        assertEquals(TranscriptionLanguageChoice.SUPPORTED.toSet(), packs.flatMap { it.tinyAsrLanguages!! }.toSet())
    }

    @Test
    fun `addresses, sizes and digests are the ones the vendored engine pins`() {
        val pinned = JSONObject(File("../third_party/hermes-asr/models.json").readText())
        packs.forEach { pack ->
            val name = pack.url.substringAfterLast('/')
            val file = pinned.getJSONObject("files").getJSONObject(name)
            assertEquals(name, file.getString("sha256"), pack.sha256)
            assertEquals(name, file.getLong("size"), pack.sizeBytes)
            assertTrue(name, "/${pinned.getString("revision")}/" in pack.url)
        }
    }

    @Test
    fun `the language picks the file, and with auto-detect any file on the phone stands for TinyASR`() {
        assertEquals("tinyasr-he", TranscriptionModelOffer.effectiveId(tiny, "he"))
        assertEquals("tinyasr-hi-mr-ur", TranscriptionModelOffer.effectiveId(tiny, "ur"))
        assertEquals(tiny, TranscriptionModelOffer.effectiveId(tiny, null))
        assertEquals("tinyasr-he", TranscriptionModelOffer.effectiveId(tiny, null, setOf(whisper, "tinyasr-he")))
        assertEquals(tiny, TranscriptionModelOffer.effectiveId(tiny, null, setOf("tinyasr-he", tiny)))
        assertEquals(whisper, TranscriptionModelOffer.effectiveId(whisper, null, setOf("tinyasr-he")))
        assertEquals("small-q5_1", TranscriptionModelOffer.effectiveId("small-q5_1", "he"))
        assertEquals("no-such-model", TranscriptionModelOffer.effectiveId("no-such-model", "he"))
    }

    @Test
    fun `TinyASR is listed once, whatever the language`() {
        val forHebrew = TranscriptionModelOffer.offered("he", whisper, packs.map { it.id }.toSet())
        assertEquals(listOf(TranscriptionModel.TINYASR_HE), forHebrew.filter { it.isTinyAsr })
        for (selected in listOf(whisper, "tinyasr-he")) for (installed in listOf(emptySet(), setOf("tinyasr-fr-de"), packs.map { it.id }.toSet())) {
            val listed = TranscriptionModelOffer.offered(null, selected, installed)
            assertEquals("$selected with $installed", 1, listed.count { it.isTinyAsr })
            assertTrue("$selected is not in its own list", listed.any { it.id == selected })
        }
    }

    @Test
    fun `a file decodes its own languages only, and auto-detect may pick another file`() {
        assertTrue(TranscriptionModelOffer.canDecode(TranscriptionModel.TINYASR_HE, "he"))
        assertFalse(TranscriptionModelOffer.canDecode(TranscriptionModel.TINYASR_HE, "en"))
        assertTrue(TranscriptionModelOffer.canDecode(TranscriptionModel.TINYASR_HE, null))
    }

    @Test
    fun `settings lists every language, a dialog for one run only those that can start`() {
        val all = TranscriptionLanguageChoice.SUPPORTED + null
        assertEquals(all, TranscriptionModelOffer.languagesOffered(all, tiny, "en"))
        val installed = setOf("tinyasr-he", "tinyasr-en-ru-uk")
        assertEquals(setOf("en", "ru", "uk", "he", null), TranscriptionModelOffer.languagesOffered(all, tiny, "en", installedIds = installed).toSet())
        assertEquals(listOf("en"), TranscriptionModelOffer.languagesOffered(all, tiny, "en", installedIds = setOf(whisper)))
        assertEquals(all, TranscriptionModelOffer.languagesOffered(all, tiny, "en", isCloud = true, installedIds = emptySet()))
    }

    @Test
    fun `every language a dialog lists runs on a model that is on the phone`() {
        val all = TranscriptionLanguageChoice.SUPPORTED + null
        for (installed in listOf(setOf("tinyasr-he"), setOf("tinyasr-fr-de", whisper))) for (setting in listOf("he", "fr", null)) {
            val inForce = TranscriptionModelOffer.effectiveId(tiny, setting, installed)
            if (inForce !in installed) continue // the dialogs open only when the model in force is there
            TranscriptionModelOffer.languagesOffered(all, inForce, setting, installedIds = installed).forEach { language ->
                val run = TranscriptionModelOffer.effectiveId(tiny, language, installed)
                assertTrue("$setting then $language with $installed gave $run", run in installed)
                assertTrue("$run cannot decode $language", TranscriptionModelOffer.canDecodeId(run, language))
            }
        }
    }

    @Test
    fun `with auto-detect the model in force follows what is on the phone, complete before partial`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = AppPreferences(context)
        prefs.setTranscriptionModelId(tiny)
        prefs.setTranscriptionLanguage(null)
        assertEquals(tiny, prefs.getTranscriptionModelId())

        val dir = ModelRepository.modelsDir(context)
        val part = ModelRepository.partFileFor(dir, TranscriptionModel.TINYASR_HE).apply { writeText("x") }
        assertEquals("tinyasr-he", prefs.getTranscriptionModelId())
        val whole = File(dir, TranscriptionModel.TINYASR_FR_DE.fileName)
        java.io.RandomAccessFile(whole, "rw").use { it.setLength(TranscriptionModel.TINYASR_FR_DE.sizeBytes) }
        assertEquals("tinyasr-fr-de", prefs.getTranscriptionModelId())
        assertEquals(TranscriptionModel.TINYASR_FR_DE, TranscriptionModelChoice.forRun(context, prefs, null))
        assertEquals(TranscriptionModel.TINYASR_HE, TranscriptionModelChoice.forRun(context, prefs, "he"))
        part.delete()
        whole.delete()
    }

    @Test
    fun `a new install starts on TinyASR, once`() {
        val prefs = AppPreferences(ApplicationProvider.getApplicationContext())
        prefs.setTranscriptionLanguage("he")
        TranscriptionModelChoice.settleFirstRun(prefs, folder.root)
        assertEquals("tinyasr-he", prefs.getTranscriptionModelId())
        prefs.setTranscriptionLanguage("fr")
        assertEquals("tinyasr-fr-de", prefs.getTranscriptionModelId())

        prefs.setTranscriptionModelId(whisper)
        TranscriptionModelChoice.settleFirstRun(prefs, folder.root)
        assertEquals(whisper, prefs.getTranscriptionModelId())
    }

    @Test
    fun `an install with a whisper model, or part of one, is left alone`() {
        assertNull(TranscriptionModelOffer.firstRunId(null, hasWhisperFile = true))
        assertNull(TranscriptionModelOffer.firstRunId("small-q5_1", hasWhisperFile = false))

        val dir = folder.root
        assertFalse(ModelRepository.hasWhisperFile(dir))
        File(dir, TranscriptionModel.TINYASR_HE.fileName).writeText("x")
        assertFalse(ModelRepository.hasWhisperFile(dir))
        val part = ModelRepository.partFileFor(dir, TranscriptionModel.SMALL_Q5_1).apply { writeText("x") }
        assertTrue(ModelRepository.hasWhisperFile(dir))
        val prefs = AppPreferences(ApplicationProvider.getApplicationContext())
        TranscriptionModelChoice.settleFirstRun(prefs, dir)
        assertNull(prefs.getStoredTranscriptionModelId())
        part.delete()
        File(dir, TranscriptionModel.DEFAULT.fileName).writeText("x")
        assertTrue(ModelRepository.hasWhisperFile(dir))
    }

    @Test
    fun `the voice detector TinyASR needs is in the app`() {
        assertEquals(2_204_103L, File("src/main/assets/silero_vad-tinyasr-0b8ad96c.onnx").length())
    }

    @Test
    fun `the language detector is in the app, and is the file published with the models`() {
        assertTrue(
            ModelRepository.verify(File("src/main/assets/tinylid-40237963.bin"), "fd4535843d26625a3267b5ca269e145007c62188da718672930bb409653e64bc"),
        )
    }
}
