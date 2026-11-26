/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import android.net.Uri
import com.baba.callvault.utils.AppLogger
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * What a recording's file looks like from its bytes: its size, its modification time and a hash of its first and last
 * 64 KB (C100). A file renamed in a file manager keeps all three; any other file of the same size does not.
 *
 * The first 64 KB holds an Ogg file's first page, serial number included, and the last holds its closing pages, so two
 * different recordings cannot match. Cheap to read (128 KB), so it can be taken for every recording in the background and
 * for the few candidates of a rescan.
 */
data class FileFingerprint(val size: Long, val modifiedMs: Long, val hash: String) {

    /** Text for the catalog column. */
    fun encode(): String = "$VERSION:$size:$modifiedMs:$hash"

    /**
     * The file's identity by its bytes alone (BabApps #431): size and the hash of its first and last 64 KB, WITHOUT the
     * modification time, which a copy to a new phone resets. What a sidecar carries so a renamed or copied file is
     * still recognised. [isSameFile] keeps using the time for the rescan's rename pairing.
     */
    fun contentKey(): String = "$VERSION:$size:$hash"

    companion object {
        private const val TAG = "CV:Fingerprint"
        private const val VERSION = "v1"
        const val WINDOW_BYTES = 64 * 1024

        /** How far two modification times may be apart and still be one file: a rename keeps it, clocks of a provider may round. */
        const val MTIME_TOLERANCE_MS = 2_000L

        private const val HEX_RADIX_MASK = 0xff

        fun parse(text: String?): FileFingerprint? {
            val parts = text?.split(':', limit = 4) ?: return null
            if (parts.size != 4 || parts[0] != VERSION || parts[3].isEmpty()) return null
            val size = parts[1].toLongOrNull() ?: return null
            val modified = parts[2].toLongOrNull() ?: return null
            return FileFingerprint(size, modified, parts[3])
        }

        /** [read] returns up to `length` bytes from `offset`. */
        fun compute(size: Long, modifiedMs: Long, read: (offset: Long, length: Int) -> ByteArray): FileFingerprint {
            val window = minOf(size, WINDOW_BYTES.toLong()).toInt()
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(size.toString().toByteArray())
            digest.update(read(0L, window))
            if (size > window) digest.update(read(size - window, window))
            val hex = digest.digest().joinToString("") { "%02x".format(it.toInt() and HEX_RADIX_MASK) }
            return FileFingerprint(size, modifiedMs, hex)
        }

        fun isSameFile(a: FileFingerprint, b: FileFingerprint): Boolean =
            a.size == b.size && a.hash == b.hash && kotlin.math.abs(a.modifiedMs - b.modifiedMs) <= MTIME_TOLERANCE_MS

        /** Reads the fingerprint of the file at [uri]; null (logged) when it cannot be read. Blocking: IO. */
        fun of(context: Context, uri: Uri, size: Long, modifiedMs: Long): FileFingerprint? = runCatching {
            if (size <= 0L) return null
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { input ->
                    val channel = input.channel
                    compute(size, modifiedMs) { offset, length ->
                        val buffer = java.nio.ByteBuffer.allocate(length)
                        channel.position(offset)
                        while (buffer.hasRemaining() && channel.read(buffer) >= 0) Unit
                        buffer.array().copyOf(buffer.position())
                    }
                }
            }
        }.onFailure { AppLogger.w(TAG, "Could not fingerprint a recording: ${it.javaClass.simpleName}: ${it.message}") }.getOrNull()
    }
}
