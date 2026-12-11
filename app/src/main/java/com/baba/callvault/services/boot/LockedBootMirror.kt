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
    private const val KEY_OUTCOME = "notice_outcome"
    private const val KEY_RECEIVED_UPTIME = "received_uptime_ms"

    private fun store(context: Context) = context.applicationContext.createDeviceProtectedStorageContext()
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /**
     * What the locked-boot step did, kept in device-protected storage so the main process can say it in the always-on log after the unlock
     * (nothing can be logged before it). [NOT_RUN] is also what is left once it has been read: a boot where the step never ran says so.
     */
    enum class Outcome {
        POSTED, FLAG_OFF, NOTIFICATIONS_OFF, NO_MANAGER, FAILED_SECURITY, FAILED_OTHER, NOT_RUN,

        /** BabApps #538: the broadcast arrived after the unlock (the OnePlus 12 on Android 16 delivered it ~7 s after the main process started): nothing was posted. */
        SKIPPED_ALREADY_UNLOCKED,

        /** BabApps #538: the unlock came between the check and the post; the notice was taken down again at once. */
        POSTED_THEN_WITHDRAWN,
    }

    /** Whether the notice may be posted at the next locked boot. */
    fun wanted(context: Context): Boolean = store(context).getBoolean(KEY_WANTED, false)

    /** The wall clock the phone read when the last locked boot posted (or declined to post), 0 when none. */
    fun lockedBootWall(context: Context): Long = store(context).getLong(KEY_LOCKED_BOOT_WALL, 0L)

    internal fun noteLockedBoot(context: Context, wallMs: Long) {
        store(context).edit().putLong(KEY_LOCKED_BOOT_WALL, wallMs).commit()
    }

    /** The phone's uptime when the locked-boot broadcast reached the receiver, -1 when none was noted: the delivery delay in the log after the unlock. */
    fun receivedAtUptimeMs(context: Context): Long = store(context).getLong(KEY_RECEIVED_UPTIME, -1L)

    internal fun noteReceivedAtUptime(context: Context, uptimeMs: Long) {
        store(context).edit().putLong(KEY_RECEIVED_UPTIME, uptimeMs).commit()
    }

    internal fun noteOutcome(context: Context, outcome: Outcome) {
        store(context).edit().putString(KEY_OUTCOME, outcome.name).commit()
    }

    /** The outcome the locked-boot step left, once: reading it resets it to [Outcome.NOT_RUN], so a later boot cannot repeat an old one. */
    fun takeOutcome(context: Context): Outcome {
        val p = store(context)
        val outcome = Outcome.entries.firstOrNull { it.name == p.getString(KEY_OUTCOME, null) } ?: Outcome.NOT_RUN
        if (outcome != Outcome.NOT_RUN) p.edit().putString(KEY_OUTCOME, Outcome.NOT_RUN.name).commit()
        return outcome
    }

    fun write(context: Context, prefs: AppPreferences = AppPreferences(context)) {
        val wanted = runCatching { prefs.isPrivilegedTransportSetUp() && prefs.getRecordingState() != RecordingState.STOPPED }.getOrDefault(false)
        write(context, wanted)
    }

    internal fun write(context: Context, wanted: Boolean) {
        runCatching { store(context).edit().putBoolean(KEY_WANTED, wanted).apply() }
    }
}
