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
        val write = Runnable { runCatching { TransportTimeline.event(context, line) } }
        if (Looper.myLooper() == Looper.getMainLooper()) Dispatchers.IO.asExecutor().execute(write) else write.run()
        AppLogger.i("CV:ModeSwitch", line.render())
    }


    @LegacyAlwaysOnLine
    fun line(context: Context, text: String) {
        val write = Runnable { runCatching { TransportTimeline.event(context, text) } }
        if (Looper.myLooper() == Looper.getMainLooper()) Dispatchers.IO.asExecutor().execute(write) else write.run()
        AppLogger.i("CV:ModeSwitch", text)
    }
}
