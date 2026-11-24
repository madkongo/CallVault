/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager

/**
 * Whether the foreground-service start from Application.onCreate is allowed (BabApps #421).
 *
 * A process woken for a broadcast or a job is "cached empty" when onCreate runs, and the receiver's own foreground-start
 * exemption is not applied yet, so Android 12+ refuses the start (measured: DENIED, then the receiver's own start
 * succeeded ~100 ms later). The start is allowed from a foreground process, or when the app is on the battery
 * allow-list (SYSTEM_ALLOW_LISTED). Otherwise the component that started the process starts the service itself.
 * Probes, not Android versions: what the process IS decides.
 */
internal object KeepAliveAppStartGate {

    /** True when the start may be attempted. An unreadable probe never blocks it: a refused start is caught and logged. */
    fun mayStart(importance: Int?, batteryExempt: Boolean?): Boolean =
        (importance != null && importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) || batteryExempt != false

    /** This process's importance, or null when it cannot be read. */
    fun importanceNow(context: Context): Int? = runCatching {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        info.importance
    }.getOrNull()

    /** Whether the app is on the battery allow-list, or null when it cannot be read. */
    fun exemptNow(context: Context): Boolean? = runCatching {
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(context.packageName)
    }.getOrNull()
}
