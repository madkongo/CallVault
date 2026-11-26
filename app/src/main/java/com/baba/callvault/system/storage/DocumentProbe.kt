/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract

/** What asking the provider about one document said. UNKNOWN is never "gone". */
enum class DocState { PRESENT, MISSING, UNKNOWN }

/**
 * Asks the provider about ONE document directly (BabApps #431 follow-up). [androidx.documentfile.provider.DocumentFile.exists] turns
 * every provider error into "false", so a lost grant, an unmounted card, a provider that is not ready or a Drive glitch read as
 * "the file is gone". Here only a FileNotFoundException or an answer with no rows is MISSING; a row is PRESENT; any other exception, a
 * null cursor or no answer is UNKNOWN. A caller must never delete data on UNKNOWN.
 */
object DocumentProbe {
    /** Whether the device has a validated network right now. A seam for tests; the real answer is NET_CAPABILITY_VALIDATED. */
    @androidx.annotation.VisibleForTesting
    internal var networkValidated: (Context) -> Boolean = { context ->
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        cm?.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    private fun isLocalProvider(uri: Uri) = uri.authority == "com.android.externalstorage.documents"

    fun stateOf(context: Context, uri: Uri): DocState {
        // "Not found" from a cloud (non-local) provider is believed only with a validated network: offline, a cloud provider
        // answers "not found" for files that are there. The same rule as the folder probe.
        val missing = { if (!isLocalProvider(uri) && !runCatching { networkValidated(context) }.getOrDefault(false)) DocState.UNKNOWN else DocState.MISSING }
        return try {
            val cursor = context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
            if (cursor == null) DocState.UNKNOWN else cursor.use {
                val extras = it.extras
                when {
                    // The provider says it is still loading or had an error: an empty answer then means nothing.
                    extras != null && extras.containsKey(DocumentsContract.EXTRA_ERROR) -> DocState.UNKNOWN
                    it.count > 0 -> DocState.PRESENT
                    extras != null && extras.containsKey(DocumentsContract.EXTRA_LOADING) -> DocState.UNKNOWN
                    else -> missing()
                }
            }
        } catch (e: java.io.FileNotFoundException) {
            missing()
        } catch (e: Exception) {
            DocState.UNKNOWN
        }
    }
}
