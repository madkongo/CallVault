/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callwatch

import android.content.Context
import com.baba.callvault.BuildConfig
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.IRecorderService

/**
 * The call watch's kill switch (design 2026-12-10 §5.17, D8): the build flag AND the beta setting, both OFF by default in release. With it
 * off the app never makes a watch call, so the recorder never registers anything and every path is today's.
 */
object CallWatchSwitch {
    /** The recorder API level that has the nine call-watch slots (§5.9). */
    const val MIN_RECORDER_LEVEL = 5

    fun isOn(buildFlag: Boolean, settingOn: Boolean): Boolean = buildFlag && settingOn

    /** A preference that cannot be read is OFF: today's path. */
    fun isOn(context: Context): Boolean =
        isOn(BuildConfig.CALL_WATCH, BuildConfig.CALL_WATCH && runCatching { AppPreferences(context).isCallWatchEnabled() }.getOrDefault(false))

    fun recorderSupports(level: Int): Boolean = level >= MIN_RECORDER_LEVEL
}

/**
 * The one door every app-side watch call goes through (design §5.18): with the switch OFF nothing is called, not even the level read; with
 * an older recorder nothing is called either. [level] is read only when the switch is on.
 */
class CallWatchGate(private val switchOn: () -> Boolean, private val level: () -> Int) {
    fun <T> ask(service: IRecorderService, block: (IRecorderService) -> T): T? {
        if (!switchOn()) return null
        if (!CallWatchSwitch.recorderSupports(level())) return null
        return block(service)
    }

    companion object {
        /** The production gate: the switch from [context], the level from the cached per-binder read. */
        fun forService(context: Context, service: IRecorderService): CallWatchGate = CallWatchGate(
            switchOn = { CallWatchSwitch.isOn(context) },
            level = { com.baba.callvault.server.RecorderApiLevel.of(service) { line -> com.baba.callvault.utils.AppLogger.w("CV:CallWatch", line.render()) } },
        )
    }
}
