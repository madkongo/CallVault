/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.text.format.Formatter
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.baba.callvault.R
import com.baba.callvault.transcription.DriveOnlyTap

/** Keeps the pinned facts of an open Drive-only confirmation across a rotation. */
val DriveOnlyPinnedSaver: Saver<DriveOnlyTap.Pinned?, Any> = Saver(
    save = { pinned -> if (pinned == null) emptyList<Any>() else listOf(pinned.name, pinned.driveUri, pinned.sizeBytes) },
    restore = { saved ->
        val parts = saved as? List<*>
        if (parts?.size == 3) DriveOnlyTap.Pinned(parts[0] as String, parts[1] as String, parts[2] as Long) else null
    },
)

/**
 * The confirmation of a Transcribe tap on a call that is only in Drive (G10 §7.5, #216): the download is named, with its size
 * when Drive gave one, and with a cloud service the upload is named too (M13).
 *
 * @param sizeBytes 0 when Drive's size is not confirmed: the text then names no size rather than a wrong one.
 * @param cloudServiceName the service the call is then sent to, or null when it is transcribed on this phone.
 */
@Composable
fun DriveOnlyTranscribeDialog(
    title: String,
    sizeBytes: Long,
    cloudServiceName: String?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val context = LocalContext.current
    val download = if (sizeBytes > 0L) {
        stringResource(R.string.drive_only_transcribe_message, Formatter.formatShortFileSize(context, sizeBytes))
    } else {
        stringResource(R.string.drive_only_transcribe_message_unknown_size)
    }
    val message = if (cloudServiceName == null) download else download + " " + stringResource(R.string.drive_only_transcribe_cloud, cloudServiceName)
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(imageVector = Icons.Filled.Cloud, contentDescription = null) },
        title = { Text(stringResource(R.string.drive_only_transcribe_title)) },
        text = {
            Text(text = title + "\n\n" + message)
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.transcript_action_transcribe_short)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.general_cancel)) } },
    )
}
