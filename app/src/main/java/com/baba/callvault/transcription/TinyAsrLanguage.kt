/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.transcription

import android.content.Context
import android.net.Uri
import com.baba.callvault.transcription.model.ModelRepository
import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.utils.AppLogger
import java.io.File

/**
 * "Detect automatically" for TinyASR, whose files each write only a few languages and must be told which one: the start of
 * the call is listened to first, and the answer picks both the language and the file.
 *
 * Measured on 252 FLEURS clips (12 for each language the app offers) made to sound like a phone line: the right language
 * for 94%. Half of the misses are Urdu taken for Hindi, which sound alike and share a file but not a script. Of the answers
 * given with at least [SURE] every one but one was right, which is what makes [Missing] worth telling the user.
 */
internal object TinyAsrLanguage {

    /** What the detector heard. */
    data class Guess(val language: String, val probability: Float)

    sealed interface Choice
    data class Found(val language: String, val model: TranscriptionModel) : Choice
    /** Clearly [language], whose file is not on the phone. Any other file would write confident nonsense. */
    data class Missing(val language: String) : Choice
    data object NoSpeech : Choice

    /** The run failed because the call is in [language], whose file is not on the phone; stored as [causeOf]. */
    class NotDownloadedException(val language: String) : IllegalStateException(causeOf(language))

    /** From here on an answer is believed even when it names a file that is not on the phone. */
    const val SURE = 0.7f

    /** How much of the call is listened to at a time. Only its first 30 s of speech count. */
    private const val STRETCH_MS = 3 * 60 * 1000L

    /** Pieces with speech that are tried before the best answer so far is taken. */
    private const val MAX_UNSURE = 3

    private const val TAG = "CV:Transcribe"
    private const val CAUSE_PREFIX = "cv:language:"

    /** The stored cause (`errorMessage`) of a call in a [language] that is not downloaded; its row names the language. */
    fun causeOf(language: String): String = CAUSE_PREFIX + language

    /** The language a stored [cause] names, or null when it is another cause. */
    fun languageOfCause(cause: String?): String? =
        cause?.takeIf { it.startsWith(CAUSE_PREFIX) }?.removePrefix(CAUSE_PREFIX)?.takeIf { it in TranscriptionLanguageChoice.SUPPORTED }

    /** [TinyAsrNative.detectLanguage]'s answer, or null for no speech. */
    fun parse(answer: String): Guess? {
        val (language, thousandths) = answer.split(' ').takeIf { it.size == 2 } ?: return null
        return Guess(language, (thousandths.toIntOrNull() ?: return null) / 1000f)
    }

    /**
     * The choice for one call, given the files on the phone ([installed]) and its audio from the start, a piece at a time:
     * a call can open with minutes of ringing or hold music.
     *
     * [detect] answers for one piece and a list of candidate languages. All of them are candidates first, so a call in a
     * language that is not downloaded is noticed rather than forced into one that is; only an unsure answer is asked again
     * among the downloaded ones.
     */
    class Chooser<A>(private val installed: List<TranscriptionModel>, private val detect: (A, List<String>) -> Guess?) {
        private var best: Pair<A, Guess>? = null
        private var heard = 0

        /** Whether no further piece is needed: one was clear, or enough were not. */
        val isSettled: Boolean get() = heard >= MAX_UNSURE || (best?.second?.probability ?: 0f) >= SURE

        fun offer(audio: A) {
            val guess = detect(audio, TranscriptionLanguageChoice.SUPPORTED) ?: return
            heard++
            if (guess.probability > (best?.second?.probability ?: -1f)) best = audio to guess
        }

        fun choice(): Choice {
            val (audio, guess) = best ?: return NoSpeech
            found(guess.language)?.let { return it }
            if (guess.probability >= SURE) return Missing(guess.language)
            return detect(audio, installed.flatMap { it.tinyAsrLanguages.orEmpty() })?.let { found(it.language) } ?: Missing(guess.language)
        }

        private fun found(language: String): Found? =
            installed.firstOrNull { it.tinyAsrLanguages?.contains(language) == true }?.let { Found(language, it) }
    }

    /**
     * The choice for the recording at [uri]. Called on the engine's thread, inside the run.
     *
     * @throws NotDownloadedException when the call's language has no file on the phone.
     * @throws InterruptedException when [shouldStop] becomes true.
     */
    fun detect(context: Context, uri: Uri, length: AudioDecoder.Length, threads: Int, shouldStop: () -> Boolean): Choice {
        val detector = VadModel.ensureLanguageDetectorExtracted(context)
        val vad = VadModel.ensureTinyAsrExtracted(context)
        if (detector == null || vad == null) error("Could not unpack the language detector")
        val chooser = Chooser<FloatArray>(ModelRepository.installedModels(context).filter { it.isTinyAsr }) { audio, candidates ->
            if (shouldStop()) throw InterruptedException("stopped while detecting the language")
            val answer = TinyAsrNative.detectLanguage(detector, vad, audio, candidates.joinToString(","), threads)
                ?: error("Could not detect the language")
            parse(answer)?.also { AppLogger.i(TAG, "Language detected: ${it.language} (${(it.probability * 100).toInt()}%)") }
        }
        if (length.declared) {
            var from = 0L
            do {
                chooser.offer(AudioDecoder.decodeRange(context, uri, from, from + STRETCH_MS, shouldStop = shouldStop).audio)
                from += STRETCH_MS
            } while (!chooser.isSettled && from < length.ms)
        } else {
            // Its container declares no length, so it cannot be sought: walked from the start until the language is clear.
            try {
                AudioDecoder.decodeWindows(context, uri, shouldStop = { chooser.isSettled || shouldStop() }) {
                    if (!chooser.isSettled) chooser.offer(it.audio)
                }
            } catch (e: InterruptedException) {
                // Ended on purpose once settled; a real stop goes on to the runner.
                if (!chooser.isSettled || shouldStop()) throw e
            }
        }
        val choice = chooser.choice()
        if (choice is Missing) throw NotDownloadedException(choice.language)
        return choice
    }

    /** The file of [model] next to the one the run was given. */
    fun pathOf(model: TranscriptionModel, runModelPath: String): String = File(File(runModelPath).parentFile, model.fileName).path
}
