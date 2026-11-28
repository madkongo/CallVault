/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.os.Looper
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import kotlinx.coroutines.Dispatchers
import com.baba.callvault.utils.safelog.SafeLine
import kotlinx.coroutines.asExecutor

/**
 * The mode switch's always-on lines (W3-G05 §0: TransportTimeline), app side only. Callers pass modes, ids, phase and outcome codes
 * and exception class names, never names, numbers, file names or `e.message`. Written off the main thread: a refused Shizuku delivery
 * is said from the main-thread bind callback, and the file append must not run there.
 */
internal object SwitchLog {
    fun line(context: Context, line: SafeLine) {
        // The writer posts a main-thread line to `cv-always-on` and builds it there, so the hop to an IO thread the String form
        // needs is not needed here (BabApps #484, F0b r2).
        runCatching { TransportTimeline.event(context, line) }
        AlwaysOnWriter.post(System.currentTimeMillis(), { _, text -> AppLogger.i("CV:ModeSwitch", CallEndLog.singleLine(text)) }, line)
    }


    @LegacyAlwaysOnLine
    fun line(context: Context, text: String) {
        val write = Runnable { runCatching { TransportTimeline.event(context, text) } }
        if (Looper.myLooper() == Looper.getMainLooper()) Dispatchers.IO.asExecutor().execute(write) else write.run()
        AppLogger.i("CV:ModeSwitch", text)
    }
}
