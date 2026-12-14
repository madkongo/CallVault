/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import androidx.annotation.StringRes
import com.baba.callvault.R
import com.baba.callvault.data.merge.MergeFailure

/** The words shown for a merge or un-merge that did not happen, in the person's language (BabApps #444, N2-097). */
@StringRes
fun MergeFailure.messageRes(): Int = when (this) {
    MergeFailure.NEEDS_TWO, MergeFailure.DUPLICATE_PART -> R.string.merge_failed_choose
    MergeFailure.NOT_AVAILABLE, MergeFailure.MERGED_NOT_ON_PHONE -> R.string.merge_failed_missing
    MergeFailure.DRIVE_DOWNLOAD_FAILED -> R.string.merge_failed_drive
    MergeFailure.FOLDER_MISSING -> R.string.merge_failed_no_folder
    MergeFailure.SAVE_FAILED -> R.string.merge_failed_save
    MergeFailure.FORMAT_MISMATCH, MergeFailure.SAMPLE_RATE_MISMATCH -> R.string.merge_failed_format
    MergeFailure.CHANNELS_MISMATCH -> R.string.merge_failed_channels
    MergeFailure.JOIN_FAILED, MergeFailure.READ_BACK_FAILED, MergeFailure.NOT_A_MERGE -> R.string.merge_failed_join
    MergeFailure.INCOMPLETE -> R.string.merge_partition
    MergeFailure.MULTIPLE_TRACKS -> R.string.merge_tracks
    MergeFailure.CATALOGUE_FAILED -> R.string.merge_library
    MergeFailure.DETAILS -> R.string.merge_details
    MergeFailure.BUSY -> R.string.merge_failed_busy
    MergeFailure.UNMERGE_RUNNING -> R.string.merge_failed_unmerge_running
    MergeFailure.CALL_ACTIVE -> R.string.merge_failed_call_active
    MergeFailure.FROZEN -> R.string.g09_frozen_toast
    MergeFailure.BUSY_DELETING -> R.string.merge_failed_busy_deleting
    MergeFailure.BEING_DELETED -> R.string.merge_failed_being_deleted
    MergeFailure.DRIVE_COPY_RUNNING -> R.string.merge_failed_drive_copy_running
    MergeFailure.NAME_UNAVAILABLE -> R.string.merge_failed_name_unavailable
    MergeFailure.STORAGE -> R.string.merge_failed_storage
}

internal fun creationFailure(context: android.content.Context, failure: MergeFailure, split: Boolean): String =
    context.getString(if (split) R.string.separate_failed else R.string.join_failed,context.getString(failure.messageRes()))
