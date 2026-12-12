/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines

/**
 * The recorder's answer to the app's two debugging-switch reads (`setting_adb_enabled`, `setting_adb_wifi_enabled`), G07-E (#368).
 *
 * Before: each read ran `/system/bin/settings get global <key>`, a script that execs `cmd`: two processes, charged to "Android System".
 * Now: one binder transaction through the recorder's OWN [InProcessSettings] behind its OWN bounded reader (the Wireless debugging watch's
 * instance is `@Synchronized`, so a hung read here must never block it). The binder thread hands the read to the reader's thread and waits
 * at most the cap; a timeout, a busy reader or a throw is "no in-process answer", never a stale value.
 *
 * On no in-process answer the old `settings get` runs only while [SpawnAllowance] allows it, and the cause is logged once. Past the cap the
 * answer is null (no reading). Both routes give the same text, trimmed: `0`, `1`, or `null` for an unset setting (what the command prints).
 */
internal class RecorderSettingRead(
    /** One bounded in-process read of a global setting: null when it did not finish in time, else the read's outcome. */
    private val inProcess: (String) -> Result<String?>?,
    /** The old route for the same dump key (a process spawn). */
    private val spawn: (String) -> String?,
    private val allowance: SpawnAllowance,
    private val nowMs: () -> Long,
    private val log: (SafeLine) -> Unit,
) {
    private val saidCauses = HashSet<String>()

    /** The text the app reads for [dumpKey], or null for a key this does not own or no reading. Blocks up to the reader's cap. */
    fun answer(dumpKey: String): String? {
        val setting = SETTINGS[dumpKey] ?: return null
        val outcome = inProcess(setting)
        if (outcome != null && outcome.isSuccess) return outcome.getOrNull()?.trim() ?: UNSET
        sayOnce(outcome?.exceptionOrNull())
        if (!allowance.tryTake(nowMs())) return null
        return spawn(dumpKey)?.trim()
    }

    private fun sayOnce(failure: Throwable?) {
        val cause = failure?.javaClass?.name ?: TIMED_OUT
        val first = synchronized(saidCauses) { saidCauses.size < MAX_CAUSES && saidCauses.add(cause) }
        if (!first) return
        log(
            if (failure == null) SafeLine.of(RecorderLines.RS_SET_READ_TIMED_OUT, Arg.count(SPAWN_FALLBACKS_PER_DAY))
            else SafeLine.of(RecorderLines.RS_SET_READ_THREW, Arg.cls(failure), Arg.count(SPAWN_FALLBACKS_PER_DAY)),
        )
    }

    companion object {
        /** The spawned fallback's own daily cap (separate from the Wireless debugging watch's). */
        const val SPAWN_FALLBACKS_PER_DAY = 50
        private const val MAX_CAUSES = 8
        private const val TIMED_OUT = "timeout"
        private const val UNSET = "null"
        private const val TAG = "CV:SettingRead"

        /** Dump key -> global setting. The caller never supplies a key: the name selects the setting. */
        private val SETTINGS = mapOf(
            "setting_adb_enabled" to "adb_enabled",
            "setting_adb_wifi_enabled" to "adb_wifi_enabled",
        )

        fun owns(dumpKey: String): Boolean = dumpKey in SETTINGS

        /** The live one, in the recorder process only (the provider is acquired on first read, not here). */
        fun create(): RecorderSettingRead {
            val settings = InProcessSettings()
            val reader = BoundedReader(RecorderWdWatchHost.READ_CAP_MS, "cv-setting-read")
            return RecorderSettingRead(
                inProcess = { key -> reader.read { runCatching { settings.getGlobal(key) } } },
                spawn = { DiagnosticDumps.run(it, null) },
                allowance = SpawnAllowance(SPAWN_FALLBACKS_PER_DAY),
                nowMs = { android.os.SystemClock.elapsedRealtime() },
                log = { AppLogger.w(TAG, it.render()) },
            )
        }
    }
}
