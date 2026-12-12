/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.baba.callvault.R
import com.baba.callvault.data.share.ShareBudget
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines

private const val TAG = "CV:Share"

/**
 * Shares a clip ("Share a part") with, optionally, what was said in it as the message text.
 *
 * The clip is a temporary file in the cache's `clips/` folder, exposed through the FileProvider for the share only.
 */
fun Context.shareClip(file: java.io.File, mime: String, text: String?) {
    if (shareIsFrozen()) return
    val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mime
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, file.nameWithoutExtension)
        if (text != null) putExtra(Intent.EXTRA_TEXT, text)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // The flag alone covers only what the extras name, so the URI has to be in the clip data too.
        clipData = ClipData.newRawUri(file.name, uri)
    }
    val chooser = Intent.createChooser(intent, getString(R.string.share_clip_chooser)).apply {
        if (this@shareClip !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    // Length only, never the words: this log can end up in a report.
    AppLogger.i(TAG, "Sharing a clip (${file.length()} bytes) with ${text?.length ?: 0} characters of transcript text")
    runCatching { startActivity(chooser) }
        .onFailure { AppLogger.w(TAG, "Could not open the share sheet for the clip '${file.name}': ${it.message}") }
}

/** One file of a share: its address, and its type when known without asking its provider (the catalog or its name's ending). */
data class ShareFile(val uri: Uri, val type: String?)

/**
 * Sends a call's files together — its recording and the transcript and summary written beside it — in one share.
 *
 * The recording's URI belongs to the documents provider and the text files to our FileProvider; both can extend a
 * read grant, and every URI goes into the [ClipData] so the grant reaches all of them. The type is one over ALL the
 * files ([ShareBudget.commonType]), decided from what the caller knows, so no provider is asked (a Drive provider can take seconds per call).
 *
 * Addresses travel in one Binder transaction, so a share whose addresses do not fit [ShareBudget] is not attempted: the user is told
 * (the Share sheet offers "Share the first N" before it gets here, so this is the safety net). A chooser that throws is told too, and
 * logged by class and count. Returns whether the chooser was opened.
 */
fun Context.shareCallFiles(files: List<ShareFile>, subject: String): Boolean {
    if (files.isEmpty() || shareIsFrozen()) return false
    val uris = files.map { it.uri }
    if (!ShareBudget.fits(uris.map { it.toString() })) {
        CallEndLog.record(this, SafeLine.of(UiLines.SHARE_OVER_BUDGET, Arg.count(files.size)))
        Toast.makeText(this, R.string.share_too_many_short, Toast.LENGTH_LONG).show()
        return false
    }
    val mime = ShareBudget.commonType(files.map { it.type })
    val clip = ClipData.newRawUri(subject, uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
    val intent = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).apply { putExtra(Intent.EXTRA_STREAM, uris.single()) }
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).apply { putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris)) }
    }.apply {
        type = mime
        putExtra(Intent.EXTRA_SUBJECT, subject)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        clipData = clip
    }
    val chooser = Intent.createChooser(intent, getString(R.string.home_share_chooser)).apply {
        if (this@shareCallFiles !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    // Counts only: names can be contacts, and this log can end up in a report.
    AppLogger.i(TAG, "Sharing ${uris.size} file(s) of type $mime")
    return runCatching { startActivity(chooser) }
        .onFailure {
            CallEndLog.record(this, SafeLine.of(UiLines.SHARE_CHOOSER_FAILED, Arg.cls(it), Arg.count(files.size)))
            Toast.makeText(this, R.string.home_share_failed, Toast.LENGTH_LONG).show()
        }
        .isSuccess
}


/**
 * G09-A F2: sharing a call, its transcript or a clip sends it out of the app, so it waits while the distribution is frozen.
 * The user is told once (a toast) and the card on Home says why. The diagnostic report ([shareLogFiles]) is exempt: it is the
 * user's own request to send logs to the maintainer, and it carries no call.
 */
internal fun Context.shareIsFrozen(): Boolean {
    return com.baba.callvault.data.settings.FreezeGate.heldForTap(this, com.baba.callvault.data.settings.FrozenConsumer.SHARE)
}
