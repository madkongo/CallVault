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
    fun stateOf(context: Context, uri: Uri): DocState = try {
        val cursor = context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
        if (cursor == null) DocState.UNKNOWN else cursor.use { if (it.count == 0) DocState.MISSING else DocState.PRESENT }
    } catch (e: java.io.FileNotFoundException) {
        DocState.MISSING
    } catch (e: Exception) {
        DocState.UNKNOWN
    }
}
