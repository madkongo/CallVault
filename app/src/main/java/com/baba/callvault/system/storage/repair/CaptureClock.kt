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

    fun elapsedMs(): Long = SystemClock.elapsedRealtime()
}
