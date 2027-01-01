/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.transcription

/**
 * JNI bridge to TinyASR. Same rules as [WhisperNative]: only [TranscriptionEngine] may call it, from its one thread,
 * and never from the recorder daemon. Both bridges live in one native library and share its abort flag and progress
 * counter, so [WhisperNative.requestAbort] and [WhisperNative.progressPercent] serve a TinyASR run too.
 */
object TinyAsrNative {
    init { System.loadLibrary("whispercv") }

    /** @return an opaque pointer to pair with exactly one [free], or 0 when either file could not be loaded. */
    external fun load(modelPath: String, vadPath: String, threads: Int): Long

    /** Releases a model from [load]. Safe to call with 0. */
    external fun free(ptr: Long)

    /**
     * Recognises [audio] (16 kHz mono float in [-1, 1]) in [language], which the model must have: TinyASR never guesses
     * ([detectLanguage] does, before it).
     * @return the words as [TinyAsrWords] reads them, or null when the pass was aborted or failed.
     */
    external fun transcribe(ptr: Long, audio: FloatArray, language: String): String?

    /**
     * Which of [candidates] (comma-separated codes) is spoken in [audio] (16 kHz mono float), from its first 30 s of speech.
     * @return the code and its probability in thousandths ("he 973"), "" when there is no speech, or null when it failed.
     */
    external fun detectLanguage(detectorPath: String, vadPath: String, audio: FloatArray, candidates: String, threads: Int): String?
}
