/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState

/**
 * The one fact [LockedBootNotice] may read before the first unlock: whether CallVault is set up and recording is on. It lives in
 * device-protected storage (the credential-encrypted preferences cannot be read until the unlock), and holds nothing private: a flag and the
 * wall time of the last locked-boot post. Written whenever the main process starts, at each boot after the unlock, and when the recording switch
 * changes; an old value is only ever wrong in the safe direction for a phone set up after its last write (no notice).
 */
object LockedBootMirror {
    internal const val FILE = "cv_locked_boot"
    private const val KEY_WANTED = "wanted"
    private const val KEY_LOCKED_BOOT_WALL = "locked_boot_wall"

    private fun store(context: Context) = context.applicationContext.createDeviceProtectedStorageContext()
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Whether the notice may be posted at the next locked boot. */
    fun wanted(context: Context): Boolean = store(context).getBoolean(KEY_WANTED, false)

    /** The wall clock the phone read when the last locked boot posted (or declined to post), 0 when none. */
    fun lockedBootWall(context: Context): Long = store(context).getLong(KEY_LOCKED_BOOT_WALL, 0L)

    internal fun noteLockedBoot(context: Context, wallMs: Long) {
        store(context).edit().putLong(KEY_LOCKED_BOOT_WALL, wallMs).apply()
    }

    fun write(context: Context, prefs: AppPreferences = AppPreferences(context)) {
        val wanted = runCatching { prefs.isPrivilegedTransportSetUp() && prefs.getRecordingState() != RecordingState.STOPPED }.getOrDefault(false)
        write(context, wanted)
    }

    internal fun write(context: Context, wanted: Boolean) {
        runCatching { store(context).edit().putBoolean(KEY_WANTED, wanted).apply() }
    }
}
