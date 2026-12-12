/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.callswitch.CarrierUidSet
import com.baba.callvault.services.recording.callswitch.Envelope
import com.baba.callvault.services.recording.callswitch.SwitchThresholds

/**
 * The far probe of a handoff call before K1 (design §2.3): opens only the loopback sink (never a voice input), reads up to [SwitchThresholds.PROBE_ACTIVE_MS], and
 * releases it in `finally`. It records NOTHING: only the sink's level over time (a peak envelope for the near test) leaves, so another app's audio cannot reach a file
 * through it. The answer:
 *  - APP_VC_PLAYER when a live voice-communication player is outside the carrier set at any poll (the sink may carry another app's call);
 *  - UNAVAILABLE when no carrier set came with the ask, the sink would not open, or a player read failed (nothing is known);
 *  - HEARD once [SwitchThresholds.PROBE_MIN_SINK_SOUND_MS] of windows carried sound; SILENT at the bound without it.
 * The detail is `<startMs>-<hex envelope>` (BOOTTIME ms of the first window, then the 20 ms-hop envelope), or empty.
 */
internal class SinkProbe(
    private val openSink: () -> SinkSource?,
    private val readUids: () -> List<Int>?,
    private val nowMs: () -> Long,
    private val boundMs: Long = SwitchThresholds.PROBE_ACTIVE_MS,
    private val pollMs: Long = SwitchThresholds.PLAYER_POLL_MS,
    /** The tester-report records (the far players' class); null in a test that does not read them. */
    private val trace: CompositeTrace? = null,
) : ProbePort {
    override fun probe(uids: CarrierUidSet?, stop: () -> Boolean): ProbeAnswer {
        if (uids == null) return ProbeAnswer(SwitchCode.UNAVAILABLE, "")
        val source = runCatching { openSink() }.getOrNull() ?: return ProbeAnswer(SwitchCode.UNAVAILABLE, "")
        try {
            val chunk = ShortArray(source.sampleRate * source.channels * CHUNK_MS / 1000)
            val mono = ArrayList<ShortArray>()
            val startMs = nowMs()
            var soundMs = 0L
            var lastPoll = Long.MIN_VALUE
            var lastClass: CarrierUidSet.PlayerClass? = null
            // Ends at the bound, a stop, a verdict, or a failed read: the time check is on every pass.
            while (!stop() && nowMs() - startMs < boundMs) {
                val now = nowMs()
                if (lastPoll == Long.MIN_VALUE || now - lastPoll >= pollMs) {
                    lastPoll = now
                    val live = readUids()
                    val cls = uids.classOf(live)
                    if (cls != lastClass) { lastClass = cls; trace?.note(CompositeTrace.Event.PLAYER_CLASS, cls.name, (live?.size ?: 0).toLong()) }
                    when (uids.classify(live)) {
                        CarrierUidSet.PlayerVerdict.FOREIGN -> return ProbeAnswer(SwitchCode.APP_VC_PLAYER, "")
                        CarrierUidSet.PlayerVerdict.UNREADABLE -> return ProbeAnswer(SwitchCode.UNAVAILABLE, "")
                        CarrierUidSet.PlayerVerdict.CARRIER_ONLY -> {}
                    }
                }
                val n = source.readNow(chunk, 0, chunk.size)
                if (n < 0) return ProbeAnswer(SwitchCode.UNAVAILABLE, "")
                if (n == 0) { runCatching { Thread.sleep(ZERO_READ_PAUSE_MS) }; continue } // a sink that returns nothing never makes this loop spin; the time bound above still ends it (r5 Kotlin M4)
                val frames = n / source.channels
                val m = ShortArray(frames) { f -> var sum = 0; for (c in 0 until source.channels) sum += chunk[f * source.channels + c]; (sum / source.channels).toShort() }
                mono += m
                if (m.maxOf { kotlin.math.abs(it.toInt()) } > SOUND_PEAK) soundMs += frames * 1000L / source.sampleRate
                if (soundMs >= SwitchThresholds.PROBE_MIN_SINK_SOUND_MS) return answer(SwitchCode.HEARD, mono, source.sampleRate, startMs)
            }
            return if (stop()) ProbeAnswer(SwitchCode.UNAVAILABLE, "") else answer(SwitchCode.SILENT, mono, source.sampleRate, startMs)
        } finally {
            runCatching { source.stop() }
            runCatching { source.release() }
        }
    }

    private fun answer(code: SwitchCode, parts: List<ShortArray>, rate: Int, startMs: Long): ProbeAnswer {
        val all = ShortArray(parts.sumOf { it.size })
        var off = 0
        for (p in parts) { System.arraycopy(p, 0, all, off, p.size); off += p.size }
        val e = Envelope.fromPcm(all, rate, startMs)
        return ProbeAnswer(code, "$startMs-${Envelope.toHex(e)}")
    }

    private companion object {
        const val CHUNK_MS = 20
        const val SOUND_PEAK = 100
        const val ZERO_READ_PAUSE_MS = 5L
    }
}
