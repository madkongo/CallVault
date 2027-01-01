/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.clips

import com.baba.callvault.data.settings.FreezeGate
import com.baba.callvault.data.settings.FrozenConsumer
import android.content.Context
import android.net.Uri
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.transcription.ChineseScript
import com.baba.callvault.transcription.DecodeSettings
import com.baba.callvault.transcription.EngineRuns
import com.baba.callvault.transcription.HeavyModelPermit
import com.baba.callvault.transcription.Interrupt
import com.baba.callvault.transcription.RunEngine
import com.baba.callvault.transcription.RunKind
import com.baba.callvault.transcription.RunToken
import com.baba.callvault.transcription.RunYield
import com.baba.callvault.transcription.TranscriptSegment
import com.baba.callvault.transcription.TranscriptionEngine
import com.baba.callvault.transcription.YieldReason
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.baba.callvault.transcription.TranscriptionEngineChoice
import com.baba.callvault.transcription.TranscriptionLanguageChoice
import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.utils.AppLogger
import kotlin.coroutines.cancellation.CancellationException

/**
 * "Transcribe just this part": transcribes the clip file itself with whatever engine the user set up (on this phone
 * or their own cloud key), and returns its lines on the call's clock. Nothing is stored — a transcript of a piece of
 * a call is not the call's transcript.
 */
object ClipTranscriber {

    private const val TAG = "CV:ClipTranscriber"

    sealed interface Outcome {
        data class Done(val lines: List<ClipLine>) : Outcome

        /** The phone's one heavy model is in use (a transcription, a summary or another clip): the permit is held. */
        data object Busy : Outcome

        /** No model downloaded, or the chosen cloud service has no key. */
        data object NotSetUp : Outcome

        /** The clip stood aside for [reason] (a call). Clips are short and user-started, so there is no resume. */
        data class Interrupted(val reason: YieldReason) : Outcome

        data class Failed(val message: String) : Outcome
    }

    /** Which engine the clip uses; the same choice a named run makes. A seam for JVM tests, which have no models. */
    internal var chooseEngine: (Context, AppPreferences, TranscriptionModel) -> TranscriptionEngineChoice =
        { context, prefs, model -> TranscriptionEngineChoice.choose(context, prefs, model, isNamedRun = true) }

    /** 0–100 while [transcribe] runs; 0 when unknown. */
    @Volatile var progressPercent: () -> Int = { 0 }
        private set

    /**
     * Transcribes [clip], cut from the recording [sourceName], under its own CLIP [RunToken] (G10 §2.6, H2): its flags
     * are new, so it never inherits an earlier Stop, and no name-based Stop reaches it. Only its own screen (leaving it
     * cancels the run) and a delete of [sourceName] end it.
     */
    suspend fun transcribe(context: Context, clip: ClipCutter.Result, range: ClipRange, sourceName: String): Outcome {
        if (FreezeGate.holds(context, FrozenConsumer.CLIP_TRANSCRIPTION)) return Outcome.Failed(context.getString(com.baba.callvault.R.string.g09_frozen_toast))
        val prefs = AppPreferences(context)
        val model = TranscriptionModel.fromId(prefs.getTranscriptionModelId()) ?: TranscriptionModel.DEFAULT
        val engine = when (val chosen = chooseEngine(context, prefs, model)) {
            is TranscriptionEngineChoice.Run -> chosen
            TranscriptionEngineChoice.WaitForModel, TranscriptionEngineChoice.CloudNotSetUp -> return Outcome.NotSetUp
        }
        val token = RunToken(RunKind.CLIP, sourceName, if (engine.isCloud) RunEngine.CLOUD else RunEngine.ON_DEVICE)
        // Busy = the permit is held by anyone (§2.3 table): a clip never waits behind an hour-long decode. The check and the
        // take are one atomic tryLock (r2), so nothing can take the permit between them.
        // Taken and registered INSIDE the try, so a throw anywhere after the take still releases the app-wide permit.
        var acquired = false
        return try {
            if (!engine.isCloud) {
                if (!HeavyModelPermit.tryAcquire(token)) return Outcome.Busy
                acquired = true
            }
            EngineRuns.register(token)
            progressPercent = engine.progressPercent
            val language = TranscriptionLanguageChoice.resolve(chosen = null, setting = prefs.getTranscriptionLanguage())
            val uri = Uri.fromFile(clip.file)
            val segments = stoppedWithScreen(context, token) {
                withContext(token) {
                    decode(engine, context, uri, language)
                }
            }
            when (val stop = token.interrupt) {
                null -> {
                    // Pinned Cantonese is stored in Hong Kong Traditional, like a whole call (BabApps item 117).
                    // ...and pinned Chinese on a Hong Kong / Taiwan phone or app (BabApps item 125).
                    val conversion = ChineseScript.forTranscript(language ?: token.detectedLanguage, ChineseScript.effectiveLocale())
                    val lines = segments.map {
                        ClipLine(it.startMs, it.endMs, ChineseScript.convert(it.text, conversion))
                    }
                    AppLogger.i(TAG, "Clip transcribed: ${lines.size} lines")
                    Outcome.Done(ClipTranscript.fromClipFile(lines, range, clip.leadInMs))
                }
                is Interrupt.Yield -> Outcome.Interrupted(stop.reason).also { AppLogger.i(TAG, "Clip stood aside: ${stop.code}") }
                else -> Outcome.Failed(stop.code).also { AppLogger.i(TAG, "Clip stopped: ${stop.code}") }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "Clip transcription failed: ${e.message}")
            Outcome.Failed(e.message ?: e.javaClass.simpleName)
        } finally {
            EngineRuns.unregister(token)
            if (acquired) HeavyModelPermit.release(token)
            progressPercent = { 0 }
        }
    }

    private suspend fun decode(engine: TranscriptionEngineChoice.Run, context: Context, uri: Uri, language: String?): List<TranscriptSegment> =
        engine.transcriber
            ?.transcribe(context, uri, engine.modelPath, language, null, null, DecodeSettings.DEFAULT)
            ?: TranscriptionEngine.transcribe(context, uri, engine.modelPath, language)

    /**
     * Runs [block], and if the caller is cancelled (the user left the screen) stops THIS clip's run at once: its own
     * token only, so a real call's transcription is never the run it reaches (the reason there used to be no abort here).
     */
    private suspend fun <T> stoppedWithScreen(context: Context, token: RunToken, block: suspend () -> T): T = coroutineScope {
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        // UNDISPATCHED: the watcher is inside its try before block() starts, so a cancel that lands at once still reaches
        // its finally and stops the clip (a not-yet-started coroutine never runs its finally, r2).
        val watcher = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { if (!finished.get()) token.interrupt(Interrupt.UserStop) }
        }
        // The call poll (G10 §2.6, carried from G10-A D6): every 2 s, off the main thread, the same RunYield reader; a clip
        // yields only to a call, as Outcome.Interrupted(CALL), and is not resumed (it is short and the user's).
        val callPoll = launch(kotlinx.coroutines.Dispatchers.IO) {
            val watch = RunYield.Watch(RunKind.CLIP)
            while (true) {
                kotlinx.coroutines.delay(CALL_POLL_MS)
                // Guarded (r1 Kotlin LOW): a reader that throws must never cancel the clip; it is asked again in 2 s.
                val reason = com.baba.callvault.utils.runCatchingSuspend { watch.reason(context, includeHotSaver = false) }.getOrNull() ?: continue
                token.interrupt(Interrupt.Yield(reason))
                break
            }
        }
        try {
            block()
        } finally {
            finished.set(true)
            watcher.cancel()
            callPoll.cancel()
        }
    }

    /** The clip's call poll period (§2.6): the same 2 s as a whole call's run. */
    private const val CALL_POLL_MS = 2_000L
}
