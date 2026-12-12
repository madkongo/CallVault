/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** Whether a document an earlier run published holds exactly the bytes of the freshly cut part (BabApps #582): size alone could adopt another file. */
internal object PublishedMatch {

    /** True only when both could be read to the end and their SHA-256 agree; any unreadable side is "no", so the part is published again. */
    fun sameBytes(context: Context, document: Uri, staged: File): Boolean = try {
        val inDocument = context.contentResolver.openInputStream(document)?.use(::digestOf)
        inDocument != null && inDocument.contentEquals(staged.inputStream().use(::digestOf))
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun digestOf(input: InputStream): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
        return digest.digest()
    }

    private const val BUFFER = 64 * 1024
}
