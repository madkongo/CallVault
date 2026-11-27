/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import android.content.Context
import android.os.SystemClock
import android.provider.Settings

/**
 * The two clock facts a staged recording carries from its first moment (G02-E §3c.3): the elapsed clock (immune to wall-clock
 * changes) and the boot it belongs to. Elapsed readings from two boots are never compared.
 */
object CaptureClock {
    /** `Settings.Global.BOOT_COUNT` (API 24+, readable by any app); -1 when it cannot be read, which never matches a journal's. */
    fun bootCount(context: Context): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1)

    @Volatile private var cached: Int? = null

    /**
     * The boot count read once per process, off the call path ([prime], at app start on a background thread). A process never
     * outlives its boot, so the value cannot go stale. Null until primed: the call-start path never does a provider read (G16 H2),
     * and a recording that starts before the prime simply has no elapsed reading (the wall-clock fallback applies).
     */
    fun cachedBootCount(): Int? = cached

    /** Reads and caches the boot count. Blocking (a Settings read): background threads only. */
    fun prime(context: Context) {
        if (cached == null) cached = bootCount(context)
    }

    fun elapsedMs(): Long = SystemClock.elapsedRealtime()
}
