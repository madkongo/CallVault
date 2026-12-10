/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.callwatch

import android.content.Context
import android.content.SharedPreferences
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.RecorderConnection
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Review C1 (design §5.6 "settings writes re-arm"): every write of a setting the armed policy reads re-arms the recorder with the new
 * policy, and recording / phone calls off disarms it ([CallWatchArming.arm] decides which). Without it the recorder kept the policy of the
 * last fresh binder, and a dead-app call was recorded against an explicit off.
 *
 * Installed only once the switch is on (at a fresh binder or the switch turned on), so with the switch off nothing is registered. A write
 * on any thread (settings screen, import, wizard) lands here on the main thread; the binder work runs on one background thread, and
 * writes that come together (a screen saving several keys) coalesce into one arm that reads the prefs after the last of them.
 */
object CallWatchPolicyWatch {
    /** Every key [CallWatchArming.policyFrom] reads. */
    val KEYS: Set<String> = setOf(
        AppPreferences.Key.RECORDING_STATE, AppPreferences.Key.CARRIER_RECORDING_ENABLED, AppPreferences.Key.AUTO_RECORD_INCOMING,
        AppPreferences.Key.AUTO_RECORD_OUTGOING, AppPreferences.Key.RECORD_FROM_ANSWER, AppPreferences.Key.IGNORE_ANONYMOUS_INCOMING,
        AppPreferences.Key.IGNORE_CROSS_COUNTRY_INCOMING, AppPreferences.Key.IGNORE_CROSS_COUNTRY_OUTGOING,
        AppPreferences.Key.IGNORE_CONTACTS_MODE_INCOMING, AppPreferences.Key.IGNORE_CONTACTS_MODE_OUTGOING, AppPreferences.Key.AUDIO_SOURCE,
        AppPreferences.Key.AUDIO_CODEC, AppPreferences.Key.AUDIO_BITRATE, AppPreferences.Key.RECORD_STEREO,
    ).map { it.id }.toSet()

    private val pending = AtomicBoolean(false)
    private val defaultExecutor: Executor by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "cv-callwatch-policy").apply { isDaemon = true } }
    }
    // SharedPreferences holds its listeners weakly: this strong reference keeps ours alive for the process.
    @Volatile private var installed: Pair<AppPreferences, SharedPreferences.OnSharedPreferenceChangeListener>? = null

    /** Idempotent. [executor] and [rearm] are for tests; production re-arms the connected recorder with Trigger.SETTING. */
    @Synchronized
    fun install(context: Context, executor: Executor? = null, rearm: ((Context) -> Unit)? = null) {
        if (installed != null) return
        val app = context.applicationContext
        val run = executor ?: defaultExecutor
        val act = rearm ?: ::rearmConnected
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key !in KEYS) return@OnSharedPreferenceChangeListener
            if (!CallWatchSwitch.isOn(app)) return@OnSharedPreferenceChangeListener
            if (!pending.compareAndSet(false, true)) return@OnSharedPreferenceChangeListener
            run.execute {
                pending.set(false) // a write after this point queues the next arm, which reads the prefs again
                runCatching { act(app) }.onFailure { com.baba.callvault.utils.AppLogger.w(TAG, "call watch: the setting re-arm failed (${it.javaClass.simpleName})") }
            }
        }
        val prefs = AppPreferences(app)
        prefs.registerChangeListener(listener)
        installed = prefs to listener
    }

    private fun rearmConnected(context: Context) {
        val svc = RecorderConnection.service ?: return // the next fresh binder arms with the current policy (onDaemonReady)
        CallWatchArming.arm(context, svc, CallWatchArming.Trigger.SETTING)
    }

    @Synchronized
    fun uninstallForTest() {
        installed?.let { (prefs, l) -> prefs.unregisterChangeListener(l) }
        installed = null
        pending.set(false)
    }

    private const val TAG = "CV:CallWatch"
}
