/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.ShellArg
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines
import io.github.muntashirakon.adb.AdbStream
import java.util.concurrent.atomic.AtomicReference

/** The bounded `pm grant` read, moved out of [AdbShell] unchanged (BabApps #554 needed the room). */
internal object GrantRead {
    /** How long the `pm grant` read may take; the grant is best-effort and runs inside the connect lock (C103). */
    private const val GRANT_READ_CAP_MS = 4_000L

    /**
     * Runs `pm grant` and returns what it printed, bounded. The unbounded read to end-of-file either threw and lost
     * the refusal text or never ended, parking the connect lock (C103). What arrived before a cap or an exception is
     * kept; a stream that never answers gives "" exactly as a failed open always did.
     */
    fun bounded(context: Context): String {
        val sink = StringBuffer()
        val streamRef: AtomicReference<AdbStream?> = AtomicReference(null)
        val t: Thread = Thread {
            runCatching {
                val s = AdbShell.openShell(context, "pm grant ${ShellArg.quote(context.packageName)} android.permission.WRITE_SECURE_SETTINGS")
                streamRef.set(s)
                s.use { ShellOutputRead.readInto(it.openInputStream(), sink) }
            }.onFailure { SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.GRANT_FAILED, Arg.failure(it))) }
        }.apply { isDaemon = true; name = "cv-grant-read" }
        t.start()
        t.join(GRANT_READ_CAP_MS)
        if (t.isAlive) {
            SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.GRANT_NO_END, Arg.ms(GRANT_READ_CAP_MS)))
            runCatching { streamRef.get()?.close() }
            t.interrupt()
        }
        return sink.toString()
    }
}
