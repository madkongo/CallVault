/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.SafeWire
import com.baba.callvault.utils.safelog.templates.RecorderLines
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * An exception nobody caught in the recorder AFTER it had started (BabApps #701), the recorder's half; the app's is
 * [com.baba.callvault.services.recording.RecorderLeftovers].
 *
 * [RecorderStartupLog] is a START-UP ring and stays silent once the recorder started, so such a crash left no trace a report could show. It goes to a
 * file of its own, one record that the next one replaces, so it can never push a start-up record out nor be read as a start-up failure:
 * `v1;epoch;bootId;uid;pid;<the failure's class and place, as a SafeWire field>`, never its message.
 *
 * It runs in a process that may be dying: one plain write, at most once per process, with no lock, no wait and no disk sync.
 */
internal object RecorderCrashLog {
    const val DUMP_KEY = "recorder_crash"
    private const val VERSION = "v1"
    private const val FIELDS = 6
    private const val MAX_CHARS = 4 * 1024

    /** [failure] is the typed field as it was sent; the app decodes it ([RecorderDiagnostics.typed]). [uid] names the file: root and shell each have their own. */
    data class Record(val epochMs: Long, val bootId: String, val uid: Int, val pid: Int, val failure: String)

    private val written = AtomicBoolean(false)

    /** Beside the start-up ring, one file per uid. */
    fun pathFor(uid: Int): String = "/data/local/tmp/cv_recorder_crash_$uid"

    /** Never throws. False: this process has written its record already, or the file could not be written. */
    fun record(t: Throwable, bootId: String, uid: Int, pid: Int, file: File): Boolean {
        if (!written.compareAndSet(false, true)) return false
        return runCatching {
            val failure = SafeWire.encode(SafeLine.of(RecorderLines.CRASH_FAILURE, Arg.failure(t)))
            file.writeText(listOf(VERSION, System.currentTimeMillis().toString(), bootId.filter { it != ';' }, uid.toString(), pid.toString(), failure).joinToString(";"))
        }.isSuccess
    }

    /** What the dump answers: the record, or "" when there is none. */
    fun dump(uid: Int): String = dump(File(pathFor(uid)))

    internal fun dump(file: File): String = runCatching { file.readText().take(MAX_CHARS) }.getOrDefault("")

    /** The record in [text], or null when it is not a whole one. */
    fun parse(text: String): Record? {
        val f = text.trim().split(';', limit = FIELDS)
        if (f.size != FIELDS || f[0] != VERSION || !SafeWire.hasField(f[FIELDS - 1])) return null
        return Record(f[1].toLongOrNull() ?: return null, f[2], f[3].toIntOrNull() ?: return null, f[4].toIntOrNull() ?: return null, f[5])
    }

    internal fun forgetForTest() = written.set(false)
}
