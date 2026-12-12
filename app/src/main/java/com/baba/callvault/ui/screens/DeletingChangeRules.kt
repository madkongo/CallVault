/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import com.baba.callvault.data.getAfterCallUnansweredHours
import android.os.Parcelable
import androidx.annotation.StringRes
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.storage.RetentionPolicy
import kotlinx.parcelize.Parcelize

/**
 * A change in Settings that makes the app delete MORE, waiting on the user's answer (G09-B, design 3.2, N2-024).
 *
 * It carries only numbers, so it survives rotation in `rememberSaveable`; what to do on Confirm is decided from [kind]
 * and the values. [from] and [fromOther] are what the rule read when it asked: at Confirm the row reads them again
 * ([DeletingChangeRules.isCurrent]) and a mismatch closes the dialog with nothing applied.
 */
@Parcelize
internal data class PendingDeletingChange(
    val kind: Kind,
    val from: Long,
    val fromOther: Long,
    val to: Long,
) : Parcelable {

    enum class Kind { LOCAL, DRIVE, LINKED_PERIOD, LINK, CAP, ASK_PAIR, ASK_DELAY }

    /** True when the thing was OFF and is being switched on, which is asked with the longer "enable" words. */
    val isTurningOn: Boolean
        get() = when (kind) {
            Kind.LOCAL, Kind.DRIVE, Kind.CAP -> from <= 0L
            Kind.LINKED_PERIOD, Kind.LINK -> from <= 0L || fromOther <= 0L
            Kind.ASK_PAIR -> true
            Kind.ASK_DELAY -> false
        }

    @get:StringRes val titleRes: Int
        get() = when (kind) {
            Kind.ASK_PAIR -> R.string.g09_unanswered_delete_title
            Kind.ASK_DELAY -> R.string.g09_shorter_delay_title
            Kind.LINK -> R.string.retention_confirm_title
            Kind.CAP -> if (isTurningOn) R.string.retention_confirm_title else R.string.g09_lower_cap_title
            else -> if (isTurningOn) R.string.retention_confirm_title else R.string.g09_shorten_title
        }

    @get:StringRes val messageRes: Int
        get() = when (kind) {
            Kind.ASK_PAIR -> R.string.g09_unanswered_delete_message
            Kind.ASK_DELAY -> R.string.g09_shorter_delay_message
            Kind.LINK -> R.string.retention_link_confirm_message
            Kind.CAP -> R.string.storage_cap_confirm_message
            else -> R.string.retention_confirm_message
        }

    @get:StringRes val confirmRes: Int
        get() = if (isTurningOn) R.string.retention_confirm_enable else R.string.g09_change_confirm
}

/** The rules: which Settings changes delete more, and whether the value they were asked from still stands. */
internal object DeletingChangeRules {

    /** What the deleting rows read now: the values a pending change was asked from. */
    data class Snapshot(val local: Int, val drive: Int, val cap: Long, val modeIsAsk: Boolean, val unansweredDeletes: Boolean, val unansweredHours: Int = 24) {
        companion object {
            fun read(prefs: AppPreferences) = Snapshot(
                local = prefs.getRetentionLocalDays(),
                drive = prefs.getRetentionDriveDays(),
                cap = prefs.getStorageCapBytes(),
                modeIsAsk = prefs.getAfterCallMode() == AppPreferences.AfterCallMode.ASK,
                unansweredDeletes = prefs.getAfterCallUnanswered() == AppPreferences.AfterCallUnanswered.DELETE_AFTER_24H,
                unansweredHours = prefs.getAfterCallUnansweredHours(),
            )
        }
    }

    /** From off or a longer period to a shorter one. Off to off, longer and "off" are not stricter. */
    private fun stricter(from: Long, to: Long): Boolean = to > 0L && (from <= 0L || to < from)

    fun localPeriod(from: Int, to: Int): PendingDeletingChange? =
        if (stricter(from.toLong(), to.toLong())) PendingDeletingChange(PendingDeletingChange.Kind.LOCAL, from.toLong(), 0L, to.toLong()) else null

    fun drivePeriod(from: Int, to: Int): PendingDeletingChange? =
        if (stricter(from.toLong(), to.toLong())) PendingDeletingChange(PendingDeletingChange.Kind.DRIVE, from.toLong(), 0L, to.toLong()) else null

    /** The one period of the linked view: it sets both, so either side getting stricter is asked. */
    fun linkedPeriod(local: Int, drive: Int, to: Int): PendingDeletingChange? =
        if (stricter(local.toLong(), to.toLong()) || stricter(drive.toLong(), to.toLong())) {
            PendingDeletingChange(PendingDeletingChange.Kind.LINKED_PERIOD, local.toLong(), drive.toLong(), to.toLong())
        } else null

    /** Linking copies the device period onto Drive: asked only when that shortens (or switches on) what Drive deletes. */
    fun link(local: Int, drive: Int): PendingDeletingChange? =
        if (RetentionPolicy.linkingShortensDrive(local, drive)) {
            PendingDeletingChange(PendingDeletingChange.Kind.LINK, local.toLong(), drive.toLong(), local.toLong())
        } else null

    fun cap(from: Long, to: Long): PendingDeletingChange? =
        if (stricter(from, to)) PendingDeletingChange(PendingDeletingChange.Kind.CAP, from, 0L, to) else null

    /** "When a call ends" Keep to Ask while "delete if I don't answer" is stored: the pair deletes (r2 M2). */
    fun askOn(modeIsKeep: Boolean, unansweredDeletes: Boolean): PendingDeletingChange? =
        if (modeIsKeep && unansweredDeletes) PendingDeletingChange(PendingDeletingChange.Kind.ASK_PAIR, 0L, 0L, ASK_HALF) else null

    /** "If I don't answer" Keep to delete while the mode is Ask: the pair deletes. */
    fun unansweredDelete(modeIsAsk: Boolean, wasDelete: Boolean): PendingDeletingChange? =
        if (modeIsAsk && !wasDelete) PendingDeletingChange(PendingDeletingChange.Kind.ASK_PAIR, 0L, 0L, DELETE_HALF) else null

    /** "Decide after" made shorter while Ask is on and Delete is chosen: calls already waiting would be deleted sooner. */
    fun shorterDelay(modeIsAsk: Boolean, unansweredDeletes: Boolean, fromHours: Int, toHours: Int): PendingDeletingChange? =
        if (modeIsAsk && unansweredDeletes && toHours < fromHours) {
            PendingDeletingChange(PendingDeletingChange.Kind.ASK_DELAY, fromHours.toLong(), 0L, toHours.toLong())
        } else null

    /** True while the value [change] was asked from is still what is stored. A mismatch closes the dialog, nothing applied. */
    fun isCurrent(change: PendingDeletingChange, now: Snapshot): Boolean = when (change.kind) {
        PendingDeletingChange.Kind.LOCAL -> now.local.toLong() == change.from
        PendingDeletingChange.Kind.DRIVE -> now.drive.toLong() == change.from
        PendingDeletingChange.Kind.LINKED_PERIOD, PendingDeletingChange.Kind.LINK ->
            now.local.toLong() == change.from && now.drive.toLong() == change.fromOther
        PendingDeletingChange.Kind.CAP -> now.cap == change.from
        PendingDeletingChange.Kind.ASK_DELAY -> now.modeIsAsk && now.unansweredDeletes && now.unansweredHours.toLong() == change.from
        PendingDeletingChange.Kind.ASK_PAIR ->
            if (change.to == ASK_HALF) !now.modeIsAsk && now.unansweredDeletes
            else now.modeIsAsk && !now.unansweredDeletes
    }

    private const val ASK_HALF = 0L
    private const val DELETE_HALF = 1L
    fun isAskHalf(change: PendingDeletingChange) = change.to == ASK_HALF
}
