/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.scrcpy

import android.annotation.SuppressLint
import android.content.Context
import androidx.annotation.WorkerThread
import com.baba.callvault.BuildConfig
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest

/**
 * ServerExtractor extracts the bundled scrcpy-server.jar from the APK's assets folder and
 * writes it to shared storage so the privileged shell process can read and execute it.
 */
object ServerExtractor {

    private val TAG = SetupTag.SERVER_EXTRACTOR

    /**
     * Ensures the scrcpy-server JAR exists at [serverPath] and has the expected SHA-256 hash.
     *
     * If the file is absent or its hash does not match, it is extracted from the APK's assets.
     * After extraction the hash is verified again to confirm.
     *
     * @param context    The app context (used to open the assets stream and resolve paths).
     * @param serverPath The absolute destination path for the JAR file.
     * @return true if the file exists and is verified; false if extraction or verification fails.
     */
    @WorkerThread // Performs file I/O and hashing, should not be called on the main thread.
    fun ensureServerFile(context: Context, serverPath: String): Boolean {
        val file = File(serverPath)
        if (file.exists() && verifyServerHash(file)) {
            SetupLog.d(TAG, SafeLine.of(SetupLines.EXTRACT_PRESENT, Arg.code(ServerFolder.of(file, context))))
            return true
        }
        SetupLog.d(TAG, SafeLine.of(SetupLines.EXTRACT_ABSENT))
        return extractFromAssets(context, file)
    }

    /**
     * Copies the server asset from the APK to the destination file, then verifies its hash.
     *
     * @param context  App context used to open assets.
     * @param destFile The [File] object to write to.
     * @return true if the file was written and its hash verified; false on any error.
     */
    private fun extractFromAssets(context: Context, destFile: File): Boolean {
        return try {
            // .use{} guarantees the asset InputStream is closed even if writeFile throws.
            // Android's low-level file descriptors are NOT garbage-collected automatically;
            // failing to close them leaks native FD handles.
            context.assets.open(BuildConfig.SCRCPY_SERVER_ASSET_NAME).use { inputStream ->
                writeFile(destFile, inputStream)
            }
            val verified = verifyServerHash(destFile)
            if (verified) {
                SetupLog.d(TAG, SafeLine.of(SetupLines.EXTRACT_DONE, Arg.code(ServerFolder.of(destFile, context))))
            } else {
                SetupLog.w(TAG, SafeLine.of(SetupLines.EXTRACT_HASH_FAILED))
            }
            verified
        } catch (e: Exception) {
            SetupLog.w(TAG, SafeLine.of(SetupLines.EXTRACT_FAILED, Arg.failure(e)))
            false
        }
    }

    /**
     * Writes the contents of [input] to [destFile], creating parent directories as needed.
     * Sets the file world-readable so the shell process (UID 2000) can open it.
     *
     * @param destFile The destination [File] to create or overwrite.
     * @param input    The [java.io.InputStream] to read from (must be open; this function does not close it).
     */
    @SuppressLint("SetWorldReadable")
    private fun writeFile(destFile: File, input: InputStream) {
        destFile.parentFile?.mkdirs()
        // FileOutputStream.use{} closes the output stream even if an IOException occurs mid-write.
        FileOutputStream(destFile).use { output ->
            val buffer = ByteArray(8 * 1024) // 8 KB copy buffer
            var bytesRead = input.read(buffer)
            while (bytesRead > 0) {
                output.write(buffer, 0, bytesRead)
                bytesRead = input.read(buffer)
            }
        }
        // Make the file readable by all users (including the shell, UID 2000).
        destFile.setReadable(true, false)
    }

    /** The bytes of a hex string; an odd or non-hex string gives an empty array (which `Arg.digest` prints as `?`). */
    private fun hexBytes(hex: String): ByteArray =
        if (hex.length % 2 != 0 || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) ByteArray(0)
        else ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /**
     * Computes the SHA-256 hash of [file] and compares it to [ScrcpyConfig.EXPECTED_SERVER_SHA256].
     *
     * @param file The [File] whose hash will be computed.
     * @return true if the file's SHA-256 matches the expected value (case-insensitive); false otherwise.
     */
    fun verifyServerHash(file: File): Boolean {
        if (!file.exists()) {
            SetupLog.e(TAG, SafeLine.of(SetupLines.EXTRACT_NOT_FOUND))
            return false
        }

        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            // Read the file in chunks to avoid loading the entire JAR into memory at once.
            file.inputStream().use { inputStream ->
                val buffer = ByteArray(8192)
                var bytesRead: Int
                // .also{ bytesRead = it } assigns the return value of read() to bytesRead
                // AND returns it, allowing it to be used as the while-loop condition.
                while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                    digest.update(buffer, 0, bytesRead)
                }
            }

            // Convert the raw digest bytes to a lowercase hex string.
            val actualBytes = digest.digest()
            val actualHash = actualBytes.joinToString("") { byte -> "%02x".format(byte) }
            val matches = actualHash.equals(ScrcpyConfig.EXPECTED_SERVER_SHA256, ignoreCase = true)
            if (!matches) {
                // The first 10 hex of each digest: enough to tell a stale or damaged file (a public file's digest, not a salted key).
                // `Arg.digest` renders the hex itself from the 32 bytes; the expected one is decoded from the build's constant.
                SetupLog.w(TAG, SafeLine.of(SetupLines.EXTRACT_SHA_MISMATCH, Arg.digest(hexBytes(ScrcpyConfig.EXPECTED_SERVER_SHA256)), Arg.digest(actualBytes)))
            }
            matches
        } catch (e: Exception) {
            SetupLog.e(TAG, SafeLine.of(SetupLines.EXTRACT_VERIFY_ERROR, Arg.failure(e)), e)
            false
        }
    }
}