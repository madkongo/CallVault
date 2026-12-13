/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The debug-only hooks of the direct capture's reopen (BabApps #569, device runs D2, D3, D7, D8, D9, D10), recorder side:
 * - `direct_read_dead=<afterMs>:<lenMs>:<code>`: the capture's FIRST record reads the error `<code>` (default -6) from `<afterMs>` after it started
 *   for `<lenMs>`, as a dead record does. Only the first record: a reopen is a fresh one.
 * - `direct_zero_run=<afterMs>:<lenMs>`: the same window, but the first record reads 0 bytes (a ring that stopped filling).
 * - `direct_mode=<afterMs>:<mode>`: from `<afterMs>` after the first mode read the capture is told this audio mode (-1 = unreadable).
 * - `direct_reopen_fail=<n>`: the first `<n>` opens of a reopen or a probe fail, as if the audio server would not give a record.
 *
 * All are read from [DebugFaults], which is [DebugFaults.NONE] in a release build, and the only way to build a wrapper is through [port],
 * [mode] and [opener], which hand back the real object untouched when the hook is not set. A test pins that nothing else constructs the
 * wrappers and that a release-build parse sets none of them.
 */
internal object DirectFaultHooks {

    /** What a read-window hook asks for: [code] from [afterMs] after the first read, for [lenMs]. */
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

    /** `direct_zero_run`: a window in which the first record reads 0 bytes (a read result of 0, not an error). */
    fun zeroRun(faults: DebugFaults.Set): ReadDead? = zeroWindows(faults).firstOrNull()

    private fun zeroWindows(faults: DebugFaults.Set): List<ReadDead> {
        val text = faults.text(DebugFaults.Fault.DIRECT_ZERO_RUN) ?: return emptyList()
        val windows = text.split('/', limit = 5)
        if (windows.size > 4) return emptyList()
        return windows.map { window ->
            val after = window.substringBefore(':').trim().toLongOrNull() ?: return emptyList()
            val len = window.substringAfter(':', "").trim().toLongOrNull() ?: return emptyList()
            if (after < 0L || len <= 0L) return emptyList()
            ReadDead(after, len, 0)
        }
    }

    /** What `direct_mode` asks for: the mode told from [afterMs] on, or null (unreadable) when [mode] is below 0. */
    class ForcedMode(val afterMs: Long, val mode: Int?, val untilMs: Long? = null)

    fun forcedMode(faults: DebugFaults.Set): ForcedMode? {
        val text = faults.text(DebugFaults.Fault.DIRECT_MODE) ?: return null
        val parts = text.split(':')
        val after = parts.getOrNull(0)?.trim()?.toLongOrNull() ?: return null
        val mode = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: return null
        if (after < 0L || mode < -1) return null
        val until = parts.getOrNull(2)?.let { it.trim().toLongOrNull() ?: return null }
        if (until != null && until <= after) return null
        return ForcedMode(after, mode.takeIf { it >= 0 }, until)
    }

    /** What `direct_mode_slow` asks for: every mode read from [afterMs] to [untilMs] takes [ms]. */
    class SlowMode(val afterMs: Long, val ms: Long, val untilMs: Long)

    fun slowMode(faults: DebugFaults.Set): SlowMode? {
        val text = faults.text(DebugFaults.Fault.DIRECT_MODE_SLOW) ?: return null
        val parts = text.split(':')
        val after = parts.getOrNull(0)?.trim()?.toLongOrNull() ?: return null
        val ms = parts.getOrNull(1)?.trim()?.toLongOrNull() ?: return null
        val until = parts.getOrNull(2)?.trim()?.toLongOrNull() ?: return null
        if (after < 0L || ms <= 0L || until <= after) return null
        return SlowMode(after, ms, until)
    }

    /** [inner], or a mode read that is forced and/or slowed as the hooks ask; the very same [inner] when neither is set. */
    fun modeRead(inner: () -> ModeReadResult, faults: DebugFaults.Set, nowMs: () -> Long = { System.nanoTime() / 1_000_000L }): () -> ModeReadResult {
        val forced = forcedMode(faults)
        val slow = slowMode(faults)
        if (forced == null && slow == null) return inner
        return ShapedModeSource(inner, forced, slow, nowMs)::read
    }

    /** [inner], or a port that reads the hook's result in its window. */
    fun port(inner: CapturePort, faults: DebugFaults.Set, nowMs: () -> Long = { System.nanoTime() / 1_000_000L }): CapturePort {
        val window = readDead(faults)?.let { listOf(it) } ?: zeroWindows(faults)
        if (window.isEmpty()) return inner
        return DeadWindowPort(inner, window, nowMs)
    }

    /** [inner], or a mode source that says the forced mode once its time has come. */
    fun mode(inner: () -> Int?, faults: DebugFaults.Set, nowMs: () -> Long = { System.nanoTime() / 1_000_000L }): () -> Int? {
        val forced = forcedMode(faults) ?: return inner
        return ForcedModeSource(inner, forced, nowMs)::read
    }

    /** [inner], or an opener whose first `direct_reopen_fail` opens fail. */
    fun opener(inner: CaptureOpener, faults: DebugFaults.Set): CaptureOpener {
        if (!faults.has(DebugFaults.Fault.DIRECT_REOPEN_FAIL)) return inner
        return FailingOpener(inner, faults.ms(DebugFaults.Fault.DIRECT_REOPEN_FAIL))
    }

    private class DeadWindowPort(private val inner: CapturePort, private val windows: List<ReadDead>, private val nowMs: () -> Long) : CapturePort by inner {
        private var startMs = -1L
        override fun read(buf: ByteArray, len: Int): Int {
            val now = nowMs()
            if (startMs < 0L) startMs = now
            val at = now - startMs
            for (dead in windows) if (at >= dead.afterMs && at - dead.afterMs < dead.lenMs) return dead.code
            return inner.read(buf, len)
        }
    }

    private class ForcedModeSource(private val inner: () -> Int?, private val forced: ForcedMode, private val nowMs: () -> Long) {
        private var startMs = -1L
        fun read(): Int? {
            val now = nowMs()
            if (startMs < 0L) startMs = now
            return if (forced.isOn(now - startMs)) forced.mode else inner()
        }
    }

    private fun ForcedMode.isOn(sinceFirstReadMs: Long): Boolean = sinceFirstReadMs >= afterMs && (untilMs == null || sinceFirstReadMs < untilMs)

    /** The mode read with the forced mode and the slow window applied; the sleep is interruptible, so a close of the watch ends it. */
    private class ShapedModeSource(
        private val inner: () -> ModeReadResult,
        private val forced: ForcedMode?,
        private val slow: SlowMode?,
        private val nowMs: () -> Long,
    ) {
        private var startMs = -1L
        fun read(): ModeReadResult {
            val now = nowMs()
            if (startMs < 0L) startMs = now
            val at = now - startMs
            if (slow != null && at >= slow.afterMs && at < slow.untilMs) {
                try { java.util.concurrent.CountDownLatch(1).await(slow.ms, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { Thread.currentThread().interrupt() }
            }
            val real = inner()
            return if (forced != null && forced.isOn(at)) ModeReadResult(forced.mode, null) else real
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
