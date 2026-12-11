/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.Context
import com.baba.callvault.BuildConfig
import com.baba.callvault.data.AppPreferences

/**
 * Which version of the Shizuku host this app last bound (W3-G05 §14.3, H4).
 *
 * Shizuku gives no version query we can rely on, and replaces a user service whose version differs from the one asked for (the
 * service version is the app's versionCode, [ShizukuBackend]). So a host of ANOTHER version is the only one a bind can replace, and
 * the app remembers the version of the last host it accepted a binder from. Absent (first run on a build that records it), unreadable
 * or different all read as "changed": the safe direction, because "changed" only runs the spare check before a bind.
 */
internal object ShizukuHostVersion {

    /** True when the host a bind would hand back may be of another version than [current]. */
    fun changed(context: Context, current: Int = BuildConfig.VERSION_CODE): Boolean =
        runCatching { AppPreferences(context).getShizukuHostVersion() != current }.getOrDefault(true)

    /** The recorded version, for tests and the dump; 0 when none. */
    fun recorded(context: Context): Int = runCatching { AppPreferences(context).getShizukuHostVersion() }.getOrDefault(0)

    /** Called on each accepted delivery: the host that answered is the version this build asked for. */
    fun record(context: Context, current: Int = BuildConfig.VERSION_CODE) {
        runCatching { AppPreferences(context).setShizukuHostVersion(current) }
    }
}
