/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.model

import android.content.Context
import com.baba.callvault.utils.AppLogger

/**
 * Why a model download's last attempt failed (G10 §7.4, #310), per model, so a queued retry can say "Server error, retrying" or
 * "Connection lost, retrying" instead of "Waiting for Wi-Fi". WorkManager keeps no output for an attempt that returned retry,
 * so the worker writes it here. Committed (a process death between the write and the retry would otherwise lose it); written
 * by the worker on its IO thread, read by the row inside its IO block. Cleared when the model is installed.
 *
 * A record that cannot be read is absent ([read] null), which the row shows as "Waiting to download": unknown never names a cause.
 */
object ModelDownloadFailures {

    enum class Kind { SERVER, NETWORK, SPACE }

    private const val TAG = "CV:ModelDownloadFailures"
    private const val FILE = "cv_model_download_failures"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Remembers [kind] for [modelId]. False when the write did not commit (logged; the row then says less, never more). */
    fun record(context: Context, modelId: String, kind: Kind): Boolean =
        commit(context, "record") { putString(modelId, kind.name) }

    /** Forgets [modelId]'s last failure: on success, and when an attempt stopped without failing. */
    fun clear(context: Context, modelId: String): Boolean =
        commit(context, "clear") { remove(modelId) }

    /** The last failure kind of [modelId], or null when there is none or it cannot be read. */
    fun read(context: Context, modelId: String): Kind? = runCatching {
        prefs(context).getString(modelId, null)?.let { stored -> Kind.entries.firstOrNull { it.name == stored } }
    }.onFailure { AppLogger.w(TAG, "Last failure unreadable: ${it.javaClass.simpleName}") }.getOrNull()

    private inline fun commit(context: Context, what: String, edit: android.content.SharedPreferences.Editor.() -> Unit): Boolean {
        val written = runCatching { prefs(context).edit().apply(edit).commit() }.getOrDefault(false)
        if (!written) AppLogger.w(TAG, "Could not $what the last failure kind")
        return written
    }
}
