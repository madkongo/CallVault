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
         * (the run stays held, the next ready signal asks again) and is told in the always-on log. [choose] is looser on purpose (a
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

        /** One decrypt on its own thread: [finished] says the thread is over (a cancelled task can still have its thread stuck in the Keystore). */
        private class KeyCheck(val finished: java.util.concurrent.atomic.AtomicBoolean, val task: java.util.concurrent.FutureTask<Boolean>)

        /** The key checks whose thread is still alive. At most [MAX_LIVE_KEY_CHECKS]: one stuck decrypt, and one fresh thread to recover with. */
        private val liveChecks = ArrayList<KeyCheck>()
        private const val MAX_LIVE_KEY_CHECKS = 2

        /**
         * A new thread per check (a decrypt stuck in the system never ends, and a single shared thread would stay blocked by it for ever),
         * bounded: with two still alive no third is started and the check answers "not ready" at once ([KeyCause.STILL_STUCK]).
         */
        private fun startKeyCheck(context: Context, service: TranscriptionService): KeyCheck? = synchronized(liveChecks) {
            liveChecks.removeAll { it.finished.get() }
            if (liveChecks.size >= MAX_LIVE_KEY_CHECKS) return null
            val finished = java.util.concurrent.atomic.AtomicBoolean(false)
            val task = java.util.concurrent.FutureTask<Boolean> {
                try {
                    keyDecrypt(context, service) != null
                } finally {
                    finished.set(true)
                }
            }
            Thread(task, "cv-key-check").apply { isDaemon = true }.start()
            KeyCheck(finished, task).also { liveChecks += it }
        }

        private val toldKeyCause: MutableSet<KeyCause> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /**
         * Why a saved key counted as not ready. A cause that comes from the phone's set-up is told once per process; a decrypt that is
         * stuck is told EACH time it blocks a check ([TIMED_OUT] when the wait ran out, [STILL_STUCK] when an earlier one still holds both
         * threads), since every one of those is a held run that stays held.
         */
        internal enum class KeyCause(val toldEveryTime: Boolean = false) { UNDECRYPTABLE, TIMED_OUT(true), STILL_STUCK(true), MAIN_THREAD }

        private fun tellKey(context: Context, cause: KeyCause) {
            if (!cause.toldEveryTime && !toldKeyCause.add(cause)) return
            CallEndLog.record(context, SafeLine.of(LibraryLines.TRANSCRIPTION_KEY_NOT_READY, Arg.code(cause)))
        }

        private fun decryptsNow(context: Context, service: TranscriptionService): Boolean {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                tellKey(context, KeyCause.MAIN_THREAD)
                return false
            }
            val check = startKeyCheck(context, service)
            if (check == null) {
                tellKey(context, KeyCause.STILL_STUCK)
                return false
            }
            return try {
                check.task.get(keyCheckTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS).also { if (!it) tellKey(context, KeyCause.UNDECRYPTABLE) }
            } catch (e: java.util.concurrent.TimeoutException) {
                check.task.cancel(true)
                tellKey(context, KeyCause.TIMED_OUT)
                false
            } catch (e: InterruptedException) {
                check.task.cancel(true)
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
            synchronized(liveChecks) { liveChecks.clear() }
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
