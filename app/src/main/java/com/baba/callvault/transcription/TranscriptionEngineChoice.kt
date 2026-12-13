/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import com.baba.callvault.transcription.cloud.CloudEndpoint
import com.baba.callvault.transcription.cloud.CloudError
import com.baba.callvault.transcription.cloud.CloudTranscriptionClient
import com.baba.callvault.transcription.cloud.CloudKeyStore
import com.baba.callvault.transcription.cloud.CloudTranscriber
import com.baba.callvault.transcription.cloud.TranscriptionService
import com.baba.callvault.transcription.model.ModelRepository
import com.baba.callvault.transcription.model.TranscriptionModel

/**
 * Which engine a transcription uses, or why it cannot run yet. Shared by the queued worker and by "transcribe just
 * this part" when sharing a clip, so both always pick the same engine the user set up.
 */
sealed interface TranscriptionEngineChoice {
    data class Run(
        val modelId: String,
        val modelPath: String,
        /** Null for the default on-device engine. */
        val transcriber: Transcriber?,
        val isCloud: Boolean,
        val progressPercent: () -> Int,
    ) : TranscriptionEngineChoice

    data object WaitForModel : TranscriptionEngineChoice
    data object CloudNotSetUp : TranscriptionEngineChoice

    companion object {
        /**
         * Whether a run could START now, strictly (BabApps #576): the installed model for an on-device run, and for a cloud service
         * its endpoint, the user's consent and a saved key that DECRYPTS (a key sealed by a Keystore key the phone has lost is no key:
         * releasing a run into it only fails it again). The decrypt is bounded ([KEY_CHECK_TIMEOUT_MS], on its own thread) and never
         * runs on the main thread, so callers are the release and hold threads only; an answer that cannot be had counts as NOT ready
         * (the run stays held, the next ready signal asks again) and is told once in the always-on log. [choose] is looser on purpose (a
         * named cloud run goes ahead and fails with a message); a hold must not be: releasing it into that failure is the loop this prevents.
         */
        fun isReady(context: Context, prefs: AppPreferences, model: TranscriptionModel, serviceOverride: TranscriptionService? = null): Boolean {
            val service = serviceOverride ?: prefs.getTranscriptionService()
            if (!service.isCloud) return ModelRepository.pathFor(context, model) != null
            return prefs.getCloudEndpoint(service) != null && prefs.hasCloudConsent(service) && keyReadable(context, service)
        }

        /** How long the key's decrypt may take before the answer is "not ready". */
        const val KEY_CHECK_TIMEOUT_MS = 3_000L

        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var keyCheckTimeoutMs: Long = KEY_CHECK_TIMEOUT_MS

        /** Test seam: the decrypt itself (null: no key, or one that cannot be decrypted). */
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var keyDecrypt: (Context, TranscriptionService) -> String? = { context, service -> CloudKeyStore(context).get(service) }

        private val keyExecutor by lazy {
            java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "cv-key-check").apply { isDaemon = true } }
        }

        private val toldKeyCause: MutableSet<KeyCause> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /** Why a saved key counted as not ready; each is told once per process. */
        internal enum class KeyCause { UNDECRYPTABLE, TIMED_OUT, MAIN_THREAD }

        private fun tellKey(context: Context, cause: KeyCause) {
            if (!toldKeyCause.add(cause)) return
            CallEndLog.record(context, SafeLine.of(LibraryLines.TRANSCRIPTION_KEY_NOT_READY, Arg.code(cause)))
        }

        private fun decryptsNow(context: Context, service: TranscriptionService): Boolean {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                tellKey(context, KeyCause.MAIN_THREAD)
                return false
            }
            val check = keyExecutor.submit<Boolean> { keyDecrypt(context, service) != null }
            return try {
                check.get(keyCheckTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS).also { if (!it) tellKey(context, KeyCause.UNDECRYPTABLE) }
            } catch (e: java.util.concurrent.TimeoutException) {
                check.cancel(true)
                tellKey(context, KeyCause.TIMED_OUT)
                false
            } catch (e: InterruptedException) {
                check.cancel(true)
                Thread.currentThread().interrupt()
                false
            } catch (e: java.util.concurrent.ExecutionException) {
                tellKey(context, KeyCause.UNDECRYPTABLE)
                false
            }
        }

        /** Test seam: whether the saved key of [service] can be decrypted now. */
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var keyReadable: (Context, TranscriptionService) -> Boolean = ::decryptsNow

        @androidx.annotation.VisibleForTesting
        internal fun resetKeyCheckForTest() {
            keyReadable = ::decryptsNow
            keyCheckTimeoutMs = KEY_CHECK_TIMEOUT_MS
            keyDecrypt = { context, service -> CloudKeyStore(context).get(service) }
            toldKeyCause.clear()
        }

        /**
         * On this phone with the installed model, or the chosen cloud service with its key (issue #48).
         *
         * A cloud service never waits for a model. Not set up (no key, or an incomplete Custom): a named
         * run still goes ahead so that one recording fails with a message saying what to fix; a sweep
         * does nothing, rather than fail every waiting call.
         */
        fun choose(
            context: Context,
            prefs: AppPreferences,
            model: TranscriptionModel,
            isNamedRun: Boolean,
            serviceOverride: TranscriptionService? = null,
            /** The one recording a one-run http OK was given for (HttpOneRun), or null. */
            oneRunName: String? = null,
        ): TranscriptionEngineChoice {
            val service = serviceOverride ?: prefs.getTranscriptionService()
            val modelPath = if (service.isCloud) null else ModelRepository.pathFor(context, model)?.absolutePath
            return when (TranscriptionRouting.route(service, modelInstalled = modelPath != null)) {
                TranscriptionRouting.Route.WAIT_FOR_MODEL -> WaitForModel
                TranscriptionRouting.Route.ON_DEVICE -> Run(
                    model.id, modelPath.orEmpty(), transcriber = null, isCloud = false,
                    progressPercent = { TranscriptionEngine.progressPercent() },
                )
                TranscriptionRouting.Route.CLOUD -> {
                    val endpoint = prefs.getCloudEndpoint(service)
                    // Consent is checked here too, not only in Settings: nothing sends audio without it.
                    val key = CloudKeyStore(context).get(service).takeIf { prefs.hasCloudConsent(service) }
                    if ((endpoint == null || key == null) && !isNamedRun) return CloudNotSetUp
                    val label = endpoint?.label ?: service.preset?.displayName ?: service.key
                    val transcriber = endpoint?.let { CloudTranscriber(it, key, CloudTranscriptionClient.forEndpoint(context, it, oneRunName = oneRunName)).asTranscriber() }
                        ?: Transcriber { _, _, _, _, _, _, _ -> throw CloudError.notSetUp(label) }
                    Run(
                        modelId = endpoint?.engineId ?: "${CloudEndpoint.ENGINE_PREFIX}${service.key}",
                        modelPath = "",
                        transcriber = transcriber,
                        isCloud = true,
                        progressPercent = { CloudTranscriber.progressPercent },
                    )
                }
            }
        }
    }
}
