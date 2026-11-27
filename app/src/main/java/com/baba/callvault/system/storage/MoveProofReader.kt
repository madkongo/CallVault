/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import com.baba.callvault.data.recordings.FileFingerprint
import com.baba.callvault.system.storage.DriveCopyProtocol.ProofMode
import com.baba.callvault.system.storage.DriveCopyProtocol.Verify
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest

/**
 * The copier's half of MSG_VERIFY (G16 §4.3): opens the Drive document "r" HERE, in the `:drive` process (C11, M11), and compares it
 * with the device file's key the app computed. The journal line carries the answer, the bytes read, the time and the mode, never the
 * URI (it holds the name).
 */
internal object MoveProofReader {

    fun verify(context: Context, data: Bundle, where: String, start: Long, log: (String) -> Unit): Bundle {
        val r = DriveCopyProtocol.readVerifyRequest(data)
            ?: return DriveCopyProtocol.failureReply("bad verify request").also { log("$where: VERIFY refused: a malformed request") }
        val fault = com.baba.callvault.server.DebugFaults.current().text(com.baba.callvault.server.DebugFaults.Fault.G16_MOVE_PROOF)
        val (answer, unseekable, bytes) = when (fault) {
            // Debug builds only (G16 §0): the answer for device runs.
            "verified" -> Triple(Verify.VERIFIED, false, 0L)
            "different" -> Triple(Verify.DIFFERENT, false, 0L)
            "gone" -> Triple(Verify.GONE, false, 0L)
            "unknown" -> Triple(Verify.UNKNOWN, false, 0L)
            "unseekable" -> Triple(Verify.UNKNOWN, true, 0L)
            else -> classify(
                open = { context.contentResolver.openFileDescriptor(r.uri, "r") },
                validated = { DocumentProbe.networkValidated(context) },
                r = r,
            )
        }
        val ms = SystemClock.elapsedRealtime() - start
        log("$where: VERIFY answered ${answer.name}${if (unseekable) " (unseekable)" else ""} bytes_read=$bytes ms=$ms mode=${r.mode.name}" +
            (if (fault != null) " (debug fault $fault)" else ""))
        return DriveCopyProtocol.verifyReply(answer, bytes, ms, unseekable)
    }

    /** The descriptor's stat: regular file and its size, read by [statOf] (a test replaces it). */
    internal data class Stat(val isRegular: Boolean, val size: Long)

    @Volatile internal var statOf: (ParcelFileDescriptor) -> Stat = { pfd ->
        val st = Os.fstat(pfd.fileDescriptor)
        Stat(OsConstants.S_ISREG(st.st_mode), st.st_size)
    }

    /**
     * One proof from one open (M1b-M1d): FileNotFound is GONE only with a validated network, else UNKNOWN; a descriptor that is not a
     * regular file or has no size is UNKNOWN(unseekable), never DIFFERENT; a different size, or a different key, is DIFFERENT; equal is
     * VERIFIED. Any other error is UNKNOWN. Returns (answer, unseekable, bytes read).
     */
    internal fun classify(open: () -> ParcelFileDescriptor?, validated: () -> Boolean, r: DriveCopyProtocol.VerifyRequest): Triple<Verify, Boolean, Long> {
        val pfd = try {
            open() ?: return Triple(Verify.UNKNOWN, false, 0L)
        } catch (e: java.io.FileNotFoundException) {
            return Triple(if (runCatching(validated).getOrDefault(false)) Verify.GONE else Verify.UNKNOWN, false, 0L)
        } catch (e: Exception) {
            return Triple(Verify.UNKNOWN, false, 0L)
        }
        return try {
            pfd.use {
                val stat = runCatching { statOf(it) }.getOrNull() ?: return Triple(Verify.UNKNOWN, true, 0L)
                if (!stat.isRegular || stat.size <= 0L) return Triple(Verify.UNKNOWN, true, 0L)
                if (stat.size != r.expectedSize) return Triple(Verify.DIFFERENT, false, 0L)
                FileInputStream(it.fileDescriptor).use { input ->
                    val (key, bytes) = when (r.mode) {
                        ProofMode.STREAMED -> streamedKey(input, stat.size)
                        ProofMode.DOWNLOADED -> wholeHash(input)
                    }
                    Triple(if (key == r.expectedKey) Verify.VERIFIED else Verify.DIFFERENT, false, bytes)
                }
            }
        } catch (e: Exception) {
            Triple(Verify.UNKNOWN, false, 0L)
        }
    }

    /** G01's content key of a seekable stream (`v1:<size>:<sha256(first+last 64 KB)>`), and the bytes it read. */
    internal fun streamedKey(input: FileInputStream, size: Long): Pair<String, Long> {
        var read = 0L
        val channel = input.channel
        val key = FileFingerprint.compute(size, 0L) { offset, length ->
            val buffer = java.nio.ByteBuffer.allocate(length)
            channel.position(offset)
            while (buffer.hasRemaining() && channel.read(buffer) >= 0) Unit
            read += buffer.position()
            buffer.array().copyOf(buffer.position())
        }.contentKey()
        return key to read
    }

    /** The SHA-256 of the whole stream (hex), and the bytes read. */
    internal fun wholeHash(input: InputStream): Pair<String, Long> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(BUFFER)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
            total += n
        }
        return digest.digest().joinToString("") { "%02x".format(it) } to total
    }

    private const val BUFFER = 64 * 1024
}
