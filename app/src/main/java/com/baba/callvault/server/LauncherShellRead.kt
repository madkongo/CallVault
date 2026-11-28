/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.integrations.adb.ShellOutputRead
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import java.io.InputStream

/**
 * The launcher's short shell reads (the daemon scan and the kill), with a cap that really fires (G06-A, BabApps #436,
 * N2-040).
 *
 * The old loop checked its 1.5 s deadline only between reads, so a read on a half-dead stream parked forever, holding
 * the heavy ADB lock. Here the whole open + read runs under [BoundedCall.runWithResource]: the caller waits at most the
 * cap, then the stream is closed (which ends the read) and the worker is interrupted. What had arrived is kept.
 *
 * What the caller gets (§4.1): the text that arrived, whether or not the read finished; null only when nothing could be
 * read (busy, or a throw with nothing read). A scan without its end marker parses as `Probe.Unknown`, and
 * StaleDaemonClearing's unchanged rule then decides (spare a growing session, otherwise kill, then launch).
 */
internal object LauncherShellRead {

    const val CAP_MS = 1_500L

    @LegacyAlwaysOnLine
    fun <R : AutoCloseable> read(
        name: String,
        open: () -> R,
        input: (R) -> InputStream,
        stopWhen: (String) -> Boolean = { false },
        park: Boolean = false,
        log: (String) -> Unit,
        capMs: Long = CAP_MS,
    ): String? {
        val sink = StringBuffer()
        val result = BoundedCall.runWithResource(name, capMs, log, open) { resource ->
            // Debug fault bringup_park_scan (release builds never set it): a read that never answers.
            if (park) Thread.sleep(Long.MAX_VALUE)
            ShellOutputRead.readInto(input(resource), sink, stopWhen)
        }
        return when (result) {
            is BoundedResult.Done, BoundedResult.NoValue -> sink.toString()
            BoundedResult.TimedOut -> {
                log("$name: gave up after $capMs ms; read ${sink.length} chars, result unknown")
                sink.toString()
            }
            BoundedResult.Busy -> {
                log("$name: an earlier read is still parked; not run, result unknown")
                null
            }
            is BoundedResult.Threw -> {
                log("$name ended early: ${result.error.javaClass.simpleName} (read ${sink.length} chars)")
                if (sink.isEmpty()) null else sink.toString()
            }
        }
    }
}
