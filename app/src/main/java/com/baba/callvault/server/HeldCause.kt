/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.LogKeyed

/**
 * Why a recorder that started never handed its binder over (W3-G13 round 2, finding 2). The recorder holds or refuses a delivery when the receiver is
 * another package, signed by another key or cannot be proven; the app then sees only "no binder", and `security_last` is unreachable without one.
 *
 * The launch stream cannot carry the cause (the daemon closes its handle on it before it starts, by design), so the recorder leaves ONE WORD in a file named
 * by its own pid and start ticks under `/data/local/tmp`, and the launcher, which printed that pid and got no binder, reads it back through its own shell
 * and removes it. The word is one of [Word]; anything else read back is ignored. No package, key, caller or number is ever in the file.
 */
internal object HeldCause {
    enum class Word(override val logKey: String) : LogKeyed {
        WRONG_KEY("wrong_key"), CANNOT_PROVE("cannot_prove"), ANOTHER_PACKAGE("another_package"),
    }

    private const val DIR = "/data/local/tmp"

    fun pathFor(pid: Int, ticks: Long): String = "$DIR/cv_held_${pid}_$ticks"

    /** Called in the recorder: leaves [word] for the launcher. Never throws (a recorder that cannot write is the recorder of before). */
    fun note(word: Word, pid: Int = android.os.Process.myPid(), ticks: Long? = ownTicks(), write: (String, String) -> Unit = ::writeFile) {
        if (ticks == null) return
        runCatching { write(pathFor(pid, ticks), word.logKey) }
    }

    /**
     * Called in the app after a launch that printed [pid] and got no binder: reads the word through [read] (a shell command's output) and returns it, or
     * null when no pid was printed, nothing was left or it is not one of the words.
     */
    fun afterNoBinder(pid: LaunchMarkers.Pid?, stopped: () -> Boolean = { false }, read: (String) -> String?): Word? {
        if (pid == null) return null
        // A call that already ended needs no cause from this launch: no shell command for it. The file stays and the next start clears it.
        // A stop that cannot be read counts as not stopped (unknown keeps today's read).
        if (runCatching { stopped() }.getOrDefault(false)) return null
        val path = pathFor(pid.pid, pid.startTicks)
        val text = runCatching { read("cat $path 2>/dev/null; rm -f $path") }.getOrNull()?.trim() ?: return null
        return Word.entries.firstOrNull { it.logKey == text }
    }

    private val LEFTOVER = Regex("""cv_held_(\d+)_(\d+)""")

    /** What [clearLeftovers] did: files removed, and files left because their recorder may still be running or could not be told. */
    data class Cleared(val deleted: Int, val kept: Int)

    /**
     * Called in the recorder at its start: removes the cause files of recorders that are GONE. The name carries the owner's pid and start ticks,
     * so a file goes only when that process no longer exists (or its pid now belongs to another process): a still-running earlier recorder
     * (a successor hand-off) has a launcher that may not have read its word yet. An owner that cannot be told is kept, never deleted.
     * Only names of exactly this form are touched; a folder that cannot be listed or a file that cannot be deleted changes nothing else.
     */
    fun clearLeftovers(
        names: () -> List<String>? = { java.io.File(DIR).list()?.toList() },
        delete: (String) -> Unit = { java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(it)) },
        ownerAlive: (Int, Long) -> Boolean? = ::processIsThere,
    ): Cleared {
        val found = runCatching { names() }.getOrNull() ?: return Cleared(0, 0)
        var deleted = 0
        var kept = 0
        for (name in found) {
            val m = LEFTOVER.matchEntire(name) ?: continue
            val pid = m.groupValues[1].toIntOrNull()
            val ticks = m.groupValues[2].toLongOrNull()
            val alive = if (pid == null || ticks == null) null else runCatching { ownerAlive(pid, ticks) }.getOrNull()
            if (alive != false) { kept++; continue }
            if (runCatching { delete("$DIR/$name") }.isSuccess) deleted++ else kept++
        }
        return Cleared(deleted, kept)
    }

    /** true: that process (same start ticks) runs; false: it is gone; null: could not be told. */
    private fun processIsThere(pid: Int, ticks: Long): Boolean? {
        val stat = try {
            String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("/proc/$pid/stat")), Charsets.UTF_8)
        } catch (e: java.nio.file.NoSuchFileException) {
            return false
        } catch (e: Exception) {
            return null
        }
        val now = StartTicks.parse(stat) ?: return null
        return now == ticks
    }

    private fun ownTicks(): Long? = runCatching {
        StartTicks.parse(String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("/proc/self/stat")), Charsets.UTF_8))
    }.getOrNull()

    private fun writeFile(path: String, text: String) {
        java.nio.file.Files.write(java.nio.file.Paths.get(path), text.toByteArray(Charsets.UTF_8))
    }
}
