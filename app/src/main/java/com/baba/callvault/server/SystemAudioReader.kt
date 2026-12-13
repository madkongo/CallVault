/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.IBinder

/**
 * Reads system audio state from the recorder process without a Context: the same route [VoipAppIdentity] and the
 * app-death watch use (`ServiceManager.getService("audio")` + `IAudioService.Stub.asInterface`), because the
 * Shizuku user service has a Context but the standalone app_process daemon may not, and a Context obtained in this
 * process poisons the capture's attribution (see VoipAudioPolicy). So both modes read the same way.
 *
 * Neither call needs a permission. Every read returns null when the platform does not answer, never throws.
 */
internal class SystemAudioReader {

    private val service: Any? = runCatching {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "audio") as? IBinder
        binder?.let { Class.forName("android.media.IAudioService\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, it) }
    }.getOrNull()

    /**
     * Methods are resolved on the public `IAudioService` interface, not on `service.javaClass`: that is the private
     * `Stub$Proxy`, whose methods may not be invokable from here (IllegalAccessException, swallowed, features silently
     * off). The same route [VoipAppIdentity] takes.
     */
    private val serviceInterface = runCatching { Class.forName("android.media.IAudioService") }.getOrNull()

    private val isMicrophoneMutedMethod = runCatching { serviceInterface?.getMethod("isMicrophoneMuted") }.getOrNull()

    /** `AudioSystem.isMicrophoneMuted()`: the native flag `AudioManager.isMicrophoneMute` reads on older releases. */
    private val audioSystemMuted = runCatching { Class.forName("android.media.AudioSystem").getMethod("isMicrophoneMuted") }.getOrNull()

    private val getModeMethod = runCatching { serviceInterface?.getMethod("getMode") }.getOrNull()

    private val getActiveRecordingConfigurations = runCatching { serviceInterface?.getMethod("getActiveRecordingConfigurations") }.getOrNull()

    /**
     * The recordings the audio service lists as active, with their holders; null when it does not answer. The pid is read
     * only where the platform exposes it (a hidden getter); the session id and uid always are.
     */
    fun activeRecordings(): List<RecordingConfigFact>? = runCatching {
        val list = getActiveRecordingConfigurations?.invoke(service) as? List<*> ?: return@runCatching null
        list.filterNotNull().map { config ->
            fun int(name: String) = runCatching { config.javaClass.getMethod(name).invoke(config) as? Int }.getOrNull()
            RecordingConfigFact(
                uid = int("getClientUid") ?: -1,
                pid = int("getClientPid")?.takeIf { it > 0 },
                sessionId = int("getClientAudioSessionId") ?: -1,
                source = int("getClientAudioSource"),
            )
        }
    }.getOrNull()

    /** The audio mode (`AudioManager.MODE_*`), or null when the audio service does not answer. */
    fun mode(): Int? = runCatching { getModeMethod?.invoke(service) as? Int }.getOrNull()

    /** The audio mode with the throwable when the call failed, so the mode watch's line can say threw and not null (BabApps #569 r4). */
    fun modeRead(): ModeReadResult = try {
        ModeReadResult(getModeMethod?.invoke(service) as? Int, null)
    } catch (t: Throwable) {
        ModeReadResult(null, (t as? java.lang.reflect.InvocationTargetException)?.cause ?: t)
    }

    /** Whether the system microphone mute is on; null when neither route answers. */
    fun microphoneMuted(): Boolean? {
        runCatching { isMicrophoneMutedMethod?.invoke(service) as? Boolean }.getOrNull()?.let { return it }
        return runCatching { audioSystemMuted?.invoke(null) as? Boolean }.getOrNull()
    }
}
