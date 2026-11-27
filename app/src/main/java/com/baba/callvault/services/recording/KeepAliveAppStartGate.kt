/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.os.PowerManager
import android.provider.Settings

/** The battery-exemption probe for the keep-alive start lines (BabApps #421). */
internal object KeepAliveAppStartGate {

    /** Whether the app is on the battery allow-list, or null when it cannot be read. */
    fun exemptNow(context: Context): Boolean? = runCatching {
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(context.packageName)
    }.getOrNull()

    /** Whether the overlay permission is granted (another foreground-start exemption), or null when it cannot be read. */
    fun canDrawOverlaysNow(context: Context): Boolean? = runCatching { Settings.canDrawOverlays(context) }.getOrNull()
}
