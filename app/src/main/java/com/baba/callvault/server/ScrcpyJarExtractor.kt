/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.BuildConfig
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * CallVault Plan 5, W3-G13 §4.2 (N2-053): PRODUCTION scrcpy-server provisioning for the privileged daemon.
 *
 * The daemon self-extracts the bundled scrcpy server from its OWN APK (`assets/scrcpy-server`) to a file the scrcpy child
 * runs as its `CLASSPATH`. What changed in G13-D1 is who may have written that file:
 *
 * - **Name:** `cv-scrcpy-<scrcpy version>-<12 hex of the server's SHA-256>.bin`. `.bin` stays (the OxygenOS `/data/local/tmp`
 *   ".jar" reaper, 7570a0443); the version and hash in the name mean an older or different server is never taken for this one.
 * - **Folder by host uid:** a shell host (uid 2000) uses `/data/local/tmp/` (shell-owned: its writers are the principal that
 *   runs the child). A ROOT host (uid 0) uses `/data/local/cv-scrcpy/`, which it creates itself under the root-owned
 *   `/data/local`; before every use the folder must be a real directory (not a link), owned by root, mode 0700, and the jar a
 *   regular file owned by root, mode 0600. If that cannot be had, the root scrcpy fallback is REFUSED ([ScrcpyJarRefused]); the
 *   shared folder is never used as root (a shell process could swap the file between the check and the load).
 * - **Every use:** the file is opened once and its SHA-256 is computed from that open descriptor, then compared with
 *   `BuildConfig.SCRCPY_SERVER_SHA256`. A mismatch, a short file or an unreadable one is extracted again to
 *   `<name>.tmp-<pid>` (same folder, exclusive create), hashed from its own descriptor and renamed over the final name.
 * - **Older copies:** after a verified extract our own older `cv-scrcpy*.bin` files are deleted from THAT folder only.
 */
internal object ScrcpyJarExtractor {

    private const val TAG = "CV:RecorderServer"

    /** ZipFile entry inside the APK holding the bundled scrcpy-server binary. */
    private val ASSET_ENTRY = "assets/${BuildConfig.SCRCPY_SERVER_ASSET_NAME}"

    private val jar by lazy {
        ScrcpyJar(
            fs = AndroidJarFs,
            version = BuildConfig.SCRCPY_VERSION,
            expectedSha256 = BuildConfig.SCRCPY_SERVER_SHA256,
            pid = android.os.Process.myPid(),
            log = { AppLogger.i(TAG, it.render()) },
        )
    }

    /**
     * Ensures a verified scrcpy server exists for this host and returns its absolute path.
     *
     * @param apkPath the daemon's own APK (passed as a launch arg, `applicationInfo.sourceDir`).
     * @throws ScrcpyJarRefused a root host that cannot have its root-only folder (the root scrcpy fallback does not run).
     * @throws IOException the asset is missing, or the extracted file still fails its hash.
     */
    @Synchronized
    fun ensureScrcpyJar(apkPath: String): String = jar.ensure {
        val zip = ZipFile(apkPath)
        val entry = zip.getEntry(ASSET_ENTRY)
        if (entry == null) {
            zip.close()
            throw IOException("APK is missing the scrcpy asset entry")
        }
        // Closing the entry stream closes the zip with it.
        object : java.io.FilterInputStream(zip.getInputStream(entry)) {
            override fun close() { try { super.close() } finally { zip.close() } }
        }
    }
}

/** Why a root host would not run scrcpy; the cause word the app reads from the capture route (W3-G13 §4.2). */
internal enum class ScrcpyRefusal { NO_ROOT_FOLDER, ROOT_FOLDER_UNSAFE }

/** The root scrcpy fallback is refused: no run, no shared folder, and the capture route says why. */
internal class ScrcpyJarRefused(val refusal: ScrcpyRefusal) : IOException("scrcpy refused: no root-only folder")

/** What the extractor needs from the file system, so the rules are tested off a phone. */
internal interface JarFs {
    data class Stat(val isDir: Boolean, val isFile: Boolean, val isLink: Boolean, val uid: Int, val mode: Int)

    fun uid(): Int

    /** `lstat` (never follows a link); null when the path does not exist. */
    fun lstat(path: String): Stat?
    fun mkdir(path: String, mode: Int)
    fun chown(path: String, uid: Int, gid: Int)
    fun chmod(path: String, mode: Int)

    /** Opens [path] ONCE and returns the SHA-256 (lower-case hex) and the length read from that open descriptor; null when unreadable. */
    fun hashOpen(path: String): Pair<String, Long>?

    /** Creates [path] exclusively (fails when it exists), writes [source] into it with [mode] (null = the process default) and closes. */
    fun writeNew(path: String, mode: Int?, source: InputStream)
    fun rename(from: String, to: String)
    fun list(dir: String): List<String>
    fun delete(path: String)
}

/** The extractor's rules over a [JarFs] (see [ScrcpyJarExtractor]). */
internal class ScrcpyJar(
    private val fs: JarFs,
    private val version: String,
    private val expectedSha256: String,
    private val pid: Int,
    private val log: (SafeLine) -> Unit,
) {

    /** The final file name: the version (file-safe characters only) and the first 12 hex of the expected hash. */
    fun jarName(): String {
        val safeVersion = version.map { if (it.isLetterOrDigit() || it == '.' || it == '-') it else '_' }.joinToString("")
        return "${OwnScrcpyServer.JAR_PREFIX}-$safeVersion-${expectedSha256.take(HASH_CHARS).lowercase()}${OwnScrcpyServer.JAR_SUFFIX}"
    }

    /** Verifies, or extracts from [source] and verifies, the jar for this host; returns its path. */
    fun ensure(source: () -> InputStream): String {
        val root = fs.uid() == ROOT_UID
        val dir = if (root) OwnScrcpyServer.ROOT_DIR else OwnScrcpyServer.SHELL_DIR
        if (root) requireRootFolder()
        val name = jarName()
        val path = "$dir/$name"
        if (verified(path, root)) return path

        val tmp = "$path$TMP_MARK$pid"
        fs.delete(tmp) // our own leftover from an earlier run with this pid
        val mode = if (root) JAR_MODE_ROOT else null
        source().use { fs.writeNew(tmp, mode, it) }
        val hashed = fs.hashOpen(tmp)
        if (hashed == null || hashed.first != expectedSha256.lowercase() || hashed.second <= 0L) {
            fs.delete(tmp)
            throw IOException("the extracted scrcpy server failed its hash check")
        }
        fs.rename(tmp, path)
        if (!verified(path, root)) throw IOException("the scrcpy server failed its check after the rename")
        val removed = removeOlder(dir, keep = name)
        log(SafeLine.of(RecorderLines.RS_SJ_EXTRACTED, Arg.bytes(hashed.second), Arg.uid(fs.uid()), Arg.count(removed)))
        return path
    }

    private fun verified(path: String, root: Boolean): Boolean {
        val st = fs.lstat(path) ?: return false
        if (!st.isFile || st.isLink) return false
        if (root && (st.uid != ROOT_UID || st.mode and MODE_BITS != JAR_MODE_ROOT)) return false
        val hashed = fs.hashOpen(path) ?: return false
        return hashed.second > 0L && hashed.first == expectedSha256.lowercase()
    }

    /** The root host's folder: made by root on first use, then checked on EVERY use; anything else refuses the fallback. */
    private fun requireRootFolder() {
        var st = fs.lstat(OwnScrcpyServer.ROOT_DIR)
        if (st == null) {
            try {
                fs.mkdir(OwnScrcpyServer.ROOT_DIR, FOLDER_MODE_ROOT)
                fs.chown(OwnScrcpyServer.ROOT_DIR, ROOT_UID, ROOT_UID)
                fs.chmod(OwnScrcpyServer.ROOT_DIR, FOLDER_MODE_ROOT)
            } catch (t: Exception) {
                refuse(ScrcpyRefusal.NO_ROOT_FOLDER)
            }
            st = fs.lstat(OwnScrcpyServer.ROOT_DIR)
        }
        val safe = st != null && st.isDir && !st.isLink && st.uid == ROOT_UID && st.mode and MODE_BITS == FOLDER_MODE_ROOT
        if (!safe) refuse(if (st == null) ScrcpyRefusal.NO_ROOT_FOLDER else ScrcpyRefusal.ROOT_FOLDER_UNSAFE)
    }

    private fun refuse(why: ScrcpyRefusal): Nothing {
        log(SafeLine.of(RecorderLines.RS_SJ_REFUSED, Arg.code(why)))
        throw ScrcpyJarRefused(why)
    }

    /** Deletes our own older server copies (and half-written temp files) in [dir] only; returns how many. */
    private fun removeOlder(dir: String, keep: String): Int {
        var n = 0
        for (entry in fs.list(dir)) {
            val ours = entry.startsWith(OwnScrcpyServer.JAR_PREFIX) &&
                (entry.endsWith(OwnScrcpyServer.JAR_SUFFIX) || OwnScrcpyServer.JAR_SUFFIX + TMP_MARK in entry)
            if (!ours || entry == keep || entry == "$keep$TMP_MARK$pid") continue
            fs.delete("$dir/$entry")
            n++
        }
        return n
    }

    companion object {
        const val ROOT_UID = 0
        private const val HASH_CHARS = 12
        private const val TMP_MARK = ".tmp-"

        /** The permission bits compared (setuid and sticky included, so a stray bit is a mismatch). */
        const val MODE_BITS = 0xFFF

        /** 0700 and 0600, written out in binary because Kotlin has no octal literal. */
        const val FOLDER_MODE_ROOT = 0b111_000_000
        const val JAR_MODE_ROOT = 0b110_000_000

        /** The SHA-256 of [bytes] as lower-case hex (what [JarFs.hashOpen] answers). */
        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
