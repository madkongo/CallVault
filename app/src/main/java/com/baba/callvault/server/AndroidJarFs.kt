/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest

/**
 * [JarFs] over the real file system, through `android.system.Os` so a link is never followed by a check (`lstat`) and the jar is
 * created exclusively (`O_EXCL`). Runs only inside the recorder host; the rules it serves are tested off a phone through a fake.
 */
internal object AndroidJarFs : JarFs {

    /** `rw-rw-rw-` before the process umask: what a plain `File.outputStream()` creates, for the shell host's unchanged file mode. */
    private const val DEFAULT_FILE_MODE = 0b110_110_110

    /** Where the hashed bytes go: nowhere (`OutputStream.nullOutputStream` is newer than minSdk 30). */
    private val DISCARD = object : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }

    override fun uid(): Int = Os.getuid()

    override fun lstat(path: String): JarFs.Stat? = try {
        val st = Os.lstat(path)
        JarFs.Stat(
            isDir = OsConstants.S_ISDIR(st.st_mode),
            isFile = OsConstants.S_ISREG(st.st_mode),
            isLink = OsConstants.S_ISLNK(st.st_mode),
            uid = st.st_uid,
            mode = st.st_mode and ScrcpyJar.MODE_BITS,
        )
    } catch (e: ErrnoException) {
        if (e.errno == OsConstants.ENOENT) null else throw e
    }

    override fun mkdir(path: String, mode: Int) = Os.mkdir(path, mode)

    override fun chown(path: String, uid: Int, gid: Int) = Os.chown(path, uid, gid)

    override fun chmod(path: String, mode: Int) = Os.chmod(path, mode)

    override fun hashOpen(path: String): Pair<String, Long>? = try {
        FileInputStream(path).use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            // One open descriptor: every byte hashed is a byte read from it, and the length counted is what was hashed.
            val total = DigestInputStream(input, digest).copyTo(DISCARD)
            digest.digest().joinToString("") { "%02x".format(it) } to total
        }
    } catch (e: java.io.IOException) {
        null
    }

    override fun writeNew(path: String, mode: Int?, source: InputStream) {
        val fd = Os.open(path, OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL, mode ?: DEFAULT_FILE_MODE)
        FileOutputStream(fd).use { out -> source.copyTo(out) }
    }

    override fun rename(from: String, to: String) = Os.rename(from, to)

    override fun list(dir: String): List<String> = java.io.File(dir).list()?.toList().orEmpty()

    override fun delete(path: String) {
        try {
            Os.remove(path)
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.ENOENT) throw e
        }
    }
}
