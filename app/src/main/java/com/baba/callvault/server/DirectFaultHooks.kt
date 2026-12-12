/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The two debug-only hooks of the direct capture's reopen (BabApps #569, device runs D2, D3, D7, D8, D10), recorder side:
 * - `direct_read_dead=<afterMs>:<lenMs>:<code>`: the capture's FIRST record reads the error `<code>` (default -6) from `<afterMs>` after it started
 *   for `<lenMs>`, as a dead record does. Only the first record: a reopen is a fresh one.
 * - `direct_reopen_fail=<n>`: the first `<n>` opens of a reopen or a probe fail, as if the audio server would not give a record.
 *
 * Both are read from [DebugFaults], which is [DebugFaults.NONE] in a release build, and the only way to build either wrapper is through
 * [port] and [opener], which hand back the real object untouched when the hook is not set. A test pins that nothing else constructs them
 * and that a release-build parse sets neither.
 */
internal object DirectFaultHooks {

    /** What `direct_read_dead` asks for, or null when it is not set or does not parse. */
    class ReadDead(val afterMs: Long, val lenMs: Long, val code: Int)

    fun readDead(faults: DebugFaults.Set): ReadDead? {
        val text = faults.text(DebugFaults.Fault.DIRECT_READ_DEAD) ?: return null
        val parts = text.split(':')
        val after = parts.getOrNull(0)?.trim()?.toLongOrNull() ?: return null
        val len = parts.getOrNull(1)?.trim()?.toLongOrNull() ?: return null
        val code = parts.getOrNull(2)?.trim()?.toIntOrNull() ?: -6
        if (after < 0L || len <= 0L || code >= 0) return null
        return ReadDead(after, len, code)
    }

    /** [inner], or a port that reads the hook's error code in its window. */
    fun port(inner: CapturePort, faults: DebugFaults.Set, nowMs: () -> Long = { System.nanoTime() / 1_000_000L }): CapturePort {
        val dead = readDead(faults) ?: return inner
        return DeadWindowPort(inner, dead, nowMs)
    }

    /** [inner], or an opener whose first `direct_reopen_fail` opens fail. */
    fun opener(inner: CaptureOpener, faults: DebugFaults.Set): CaptureOpener {
        if (!faults.has(DebugFaults.Fault.DIRECT_REOPEN_FAIL)) return inner
        return FailingOpener(inner, faults.ms(DebugFaults.Fault.DIRECT_REOPEN_FAIL))
    }

    private class DeadWindowPort(private val inner: CapturePort, private val dead: ReadDead, private val nowMs: () -> Long) : CapturePort by inner {
        private var startMs = -1L
        override fun read(buf: ByteArray, len: Int): Int {
            val now = nowMs()
            if (startMs < 0L) startMs = now
            val at = now - startMs
            if (at >= dead.afterMs && at < dead.afterMs + dead.lenMs) return dead.code
            return inner.read(buf, len)
        }
    }

    private class FailingOpener(private val inner: CaptureOpener, private val failures: Long) : CaptureOpener by inner {
        private var attempts = 0L
        override fun open(firstChannels: Int): OpenedDirect? {
            if (attempts++ < failures) return null
            return inner.open(firstChannels)
        }
    }
}
