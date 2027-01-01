/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.work.NetworkType
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.transcription.cloud.CloudKeyStore
import com.baba.callvault.transcription.cloud.TranscriptionService
import com.baba.callvault.transcription.model.ModelRepository
import com.baba.callvault.transcription.model.TranscriptionModel

/**
 * The few decisions that differ between transcribing on the phone and with a cloud service (issue #48),
 * as pure functions so each is testable without WorkManager, a model or a network.
 */
object TranscriptionRouting {

    /** What a transcription run should do with the current settings. */
    enum class Route {
        /** whisper.cpp on this phone, with the installed model. */
        ON_DEVICE,

        /** A cloud service; no local model is needed. */
        CLOUD,

        /** On this phone, but the model is not on it yet: wait (the download may be in flight). */
        WAIT_FOR_MODEL,
    }

    fun route(service: TranscriptionService, modelInstalled: Boolean): Route = when {
        service.isCloud -> Route.CLOUD
        modelInstalled -> Route.ON_DEVICE
        else -> Route.WAIT_FOR_MODEL
    }

    /**
     * Whether a tap on Transcribe can start now — the gate before the "No speech model yet" dialog.
     * A cloud service never needs the model; a missing key fails that one run with a clear message.
     */
    fun canStart(context: Context): Boolean {
        val prefs = AppPreferences(context)
        val service = prefs.getTranscriptionService()
        if (service.isCloud) return true
        val model = TranscriptionModel.fromId(prefs.getTranscriptionModelId()) ?: TranscriptionModel.DEFAULT
        return ModelRepository.isInstalled(context, model)
    }

    /**
     * 📐 What a cloud run is quoted as: a few seconds of setup plus a tenth of the call. A guess with
     * headroom, not a measurement — it covers the local decode and the upload; the service itself
     * usually answers in seconds. Not learned per phone: a network's speed is not a property of it.
     */
    val CLOUD_RUN_COST = TranscriptionEstimate.RunCost(loadMs = 3_000L, rtf = 0.1)

    /** The run cost to quote for the current settings. */
    fun runCost(prefs: AppPreferences): TranscriptionEstimate.RunCost = runCost(prefs, prefs.getTranscriptionService())

    /** The run cost to quote for [service], whatever the setting says ("transcribe again" can pick, #72). */
    fun runCost(prefs: AppPreferences, service: TranscriptionService): TranscriptionEstimate.RunCost {
        if (service.isCloud) return CLOUD_RUN_COST
        val model = TranscriptionModel.fromId(prefs.getTranscriptionModelId()) ?: TranscriptionModel.DEFAULT
        return prefs.getRunCost(model)
    }

    /**
     * As above for a run on [model], which a language picked for that run alone may have changed
     * ([com.baba.callvault.transcription.model.TranscriptionModelChoice.forRun]).
     */
    fun runCost(prefs: AppPreferences, service: TranscriptionService, model: TranscriptionModel): TranscriptionEstimate.RunCost =
        if (service.isCloud) CLOUD_RUN_COST else prefs.getRunCost(model)

    /** [language] when it can decide which model a run on [service] (a key; null: the setting's) needs, else null: a cloud needs none. */
    fun languageForModel(context: Context, service: String?, language: String?): String? {
        val engine = service?.let { TranscriptionService.fromKey(it) } ?: AppPreferences(context).getTranscriptionService()
        return language.takeUnless { engine.isCloud }
    }

    /**
     * The engines a "transcribe again" (#72) can use now: this phone when its model is installed, and every
     * cloud service already set up (address, key and the user's consent to send). The setting comes first.
     */
    fun readyServices(context: Context): List<TranscriptionService> {
        val prefs = AppPreferences(context)
        val ready = TranscriptionService.entries.filter { service ->
            if (!service.isCloud) {
                val model = TranscriptionModel.fromId(prefs.getTranscriptionModelId()) ?: TranscriptionModel.DEFAULT
                ModelRepository.isInstalled(context, model)
            } else runCatching {
                prefs.getCloudEndpoint(service) != null &&
                    CloudKeyStore(context).get(service) != null &&
                    prefs.hasCloudConsent(service)
            }.getOrDefault(false)
        }
        return orderedSettingFirst(ready, prefs.getTranscriptionService())
    }

    internal fun orderedSettingFirst(
        ready: List<TranscriptionService>,
        setting: TranscriptionService,
    ): List<TranscriptionService> = ready.sortedBy { if (it == setting) 0 else 1 }

    /**
     * Whether tapping Transcribe skips the "this keeps your phone busy" confirmation: with a cloud service
     * the phone stays idle and the run takes seconds, and the send itself was agreed to once, in Settings.
     */
    fun skipsRunConfirmation(prefs: AppPreferences): Boolean = prefs.getTranscriptionService().isCloud

    /** Whether to word the estimate as "may take a while": only an on-device model never timed here. */
    fun isFirstRun(prefs: AppPreferences): Boolean {
        if (prefs.getTranscriptionService().isCloud) return false
        val model = TranscriptionModel.fromId(prefs.getTranscriptionModelId()) ?: TranscriptionModel.DEFAULT
        return !prefs.hasMeasuredRun(model.id)
    }

    /** The WorkManager constraints one run is held to. */
    data class RunConstraints(val requiresCharging: Boolean, val networkType: NetworkType)

    /**
     * On the phone, no network is needed and charging follows the setting. A cloud run also needs a
     * network: unmetered (Wi-Fi) unless the user allowed mobile data. Charging still follows the
     * setting — the local decode is real CPU on a long call, and the user chose that rule.
     */
    fun constraints(isCloud: Boolean, allowMobileData: Boolean, requiresCharging: Boolean, driveOnly: NetworkType? = null): RunConstraints {
        val own = when {
            !isCloud -> NetworkType.NOT_REQUIRED
            allowMobileData -> NetworkType.NOT_ROAMING
            else -> NetworkType.UNMETERED
        }
        return RunConstraints(requiresCharging = requiresCharging, networkType = if (driveOnly == null) own else stricter(own, driveOnly))
    }

    /**
     * The network a tap on a call that is only in Drive waits for (G10 §7.5): unmetered when "Back up to Drive only on
     * unmetered Wi-Fi" is on (G16-C `driveWifiOnly`, only read here), else any connection.
     */
    fun driveNetwork(driveWifiOnly: Boolean): NetworkType = if (driveWifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED

    /** The stricter of two network rules: none, any, not roaming, unmetered. */
    private fun stricter(a: NetworkType, b: NetworkType): NetworkType = if (strictness(a) >= strictness(b)) a else b

    private fun strictness(type: NetworkType): Int = when (type) {
        NetworkType.UNMETERED -> 3
        NetworkType.NOT_ROAMING -> 2
        NetworkType.CONNECTED -> 1
        else -> 0
    }

    /**
     * How many times a cloud run that met a passing failure (429, 5xx, no network) is retried with
     * WorkManager's back-off before the recording is marked failed. Without a cap a service that stays
     * down would be retried for ever, hours apart, with nothing on screen saying why.
     */
    const val MAX_CLOUD_ATTEMPTS = 5

    /** Whether this attempt may still end in a retry rather than a failure. */
    fun mayRetryCloud(runAttemptCount: Int): Boolean = runAttemptCount + 1 < MAX_CLOUD_ATTEMPTS
}
