/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Why a bounded ADB connect did not connect, for the trace (BabApps #519 item 4). A connect that THREW says its exception class only
 * (never the message). A connect that returned false has no reason from the library, so the line says what CAN be read: how long it
 * took and, for a loopback port, whether the port accepts a plain TCP connection (adbd is listening and the handshake did not
 * complete) or not (nothing listens). [Why.plain] is the short, stable cause the trace dedupes by; [Why.shown] is what is said.
 */
internal object ConnectWhy {

    class Why(val plain: SafeLine, val shown: SafeLine)

    private const val PROBE_MS = 300

    fun of(thrown: Throwable?, elapsedMs: Long, probePort: Int?, accepts: (Int) -> Boolean? = ::accepts): Why {
        val plain = TraceText.failureCause(thrown)
        if (thrown != null || probePort == null) return Why(plain, plain)
        val word = when (accepts(probePort)) {
            true -> WdLines.LB_PORT_ACCEPTS
            false -> WdLines.LB_PORT_REFUSED
            null -> WdLines.LB_PORT_UNREAD
        }
        return Why(plain, SafeLine.of(WdLines.LB_FALSE_WHY, Arg.ms(elapsedMs), Arg.line(SafeLine.of(word))))
    }

    /** Whether 127.0.0.1:[port] accepts a TCP connection within [PROBE_MS]: true, false (refused) or null (no answer, bad port, any other error). */
    fun accepts(port: Int): Boolean? = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), PROBE_MS) }
        true
    } catch (_: java.net.ConnectException) {
        false
    } catch (_: Exception) {
        null
    }
}
