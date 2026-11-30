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
    fun afterNoBinder(pid: LaunchMarkers.Pid?, read: (String) -> String?): Word? {
        if (pid == null) return null
        val path = pathFor(pid.pid, pid.startTicks)
        val text = runCatching { read("cat $path 2>/dev/null; rm -f $path") }.getOrNull()?.trim() ?: return null
        return Word.entries.firstOrNull { it.logKey == text }
    }

    private fun ownTicks(): Long? = runCatching {
        StartTicks.parse(String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("/proc/self/stat")), Charsets.UTF_8))
    }.getOrNull()

    private fun writeFile(path: String, text: String) {
        java.nio.file.Files.write(java.nio.file.Paths.get(path), text.toByteArray(Charsets.UTF_8))
    }
}
