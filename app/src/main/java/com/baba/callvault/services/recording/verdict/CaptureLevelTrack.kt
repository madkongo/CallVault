/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

/**
 * How loud one channel was: exact digital zero, dither (non-zero, never over 100) or sound (over 100). A ZERO run is exact; a
 * non-zero run is SOUND when any window in it was over 100 and DITHER when none was, so speech flickering above and below the
 * dither level is one run (BabApps #432, round 2: the verdict needs exact zeros and "any sound", nothing finer).
 */
enum class LevelClass(val code: Char) {
    ZERO('Z'), DITHER('D'), SOUND('S'),

    /**
     * A span the capture did not measure: the recorder took the capture over after the platform took it away, and the file holds silence
     * for the time between (G02-D2, BabApps #400). Not silence, not sound: every judgement leaves it out, exactly as it leaves out a
     * muted or held span, and it never breaks nor starts a run of zeros.
     */
    GAP('G');

    companion object {
        /** The loudest sample of a window decides its class; 100 is the same silence peak the whole-call check uses. */
        const val DITHER_PEAK = 100

        fun of(peak: Int): LevelClass = when {
            peak <= 0 -> ZERO
            peak <= DITHER_PEAK -> DITHER
            else -> SOUND
        }

        fun fromCode(c: Char): LevelClass? = entries.firstOrNull { it.code == c }
    }
}

/**
 * What every 100 ms window of a capture sounded like, per channel (BabApps #432). The old summary was one `tail0` for the
 * whole mix; with the record every judgement (from the answer offset, per channel, minus the mute and hold spans) is a pure
 * function over this, and the meter needs no knowledge of the call. Run-length encoded: an hour is at most 36 000 windows
 * and usually a few hundred runs. Immutable.
 *
 * Crosses the recorder binder as one `levels2:` line, capped at [MAX_LINE_CHARS]; past the cap the line is cut and says
 * `trunc=1`, and the cut part is NOT measured (never read as silence, never as sound).
 */
class CaptureLevelTrack private constructor(
    val channels: Int,
    /** Windows measured (all channels have exactly this many). */
    val windows: Int,
    private val runs: List<List<Run>>,
    /** The line was cut at the size cap: the capture ran longer than [windows] windows. */
    val truncated: Boolean,
) {
    /**
     * A run of windows. [firstSound] and [lastSound] are the indexes, within the run, of its first and last SOUND window (-1 when
     * none): a RANGE, so a run clipped at the answer offset can tell whether any of its sound lies at or after the offset (a
     * single first-sound point could not: ringback running into speech has its first sound before the offset and its speech after).
     */
    data class Run(val level: LevelClass, val count: Int, val firstSound: Int = -1, val lastSound: Int = -1)

    val millis: Long get() = windows.toLong() * WINDOW_MS

    /** The class of [channel] in window [index]; null when out of range. */
    fun classAt(channel: Int, index: Int): LevelClass? {
        if (channel !in 0 until channels || index !in 0 until windows) return null
        var at = 0
        for (run in runs[channel]) {
            at += run.count
            if (index < at) return run.level
        }
        return null
    }

    /**
     * The windows of [channel] from [fromWindow] (inclusive) to [toWindow] (exclusive), as runs clipped to that range. A clipped
     * SOUND run stays SOUND when any of its sound may lie inside the clip: its sound range [first, last] reaches into it. That is
     * deliberately generous for a run whose sound has a gap (the middle is not stored): a clip that falls inside the gap reads as
     * sound, which errs toward "heard" and never toward a false "nothing heard". Clip from a point to the end only, and never re-clip
     * a clipped run: a run clipped on both sides, or clipped twice, reports its sound range as the clip's own and is generous.
     */
    fun runsIn(channel: Int, fromWindow: Int, toWindow: Int): List<Run> {
        if (channel !in 0 until channels) return emptyList()
        val from = fromWindow.coerceAtLeast(0)
        val to = toWindow.coerceAtMost(windows)
        if (from >= to) return emptyList()
        val out = ArrayList<Run>()
        var at = 0
        for (run in runs[channel]) {
            val runFrom = maxOf(at, from)
            val runTo = minOf(at + run.count, to)
            if (runTo > runFrom) {
                val len = runTo - runFrom
                if (run.level != LevelClass.SOUND) {
                    out += Run(run.level, len)
                } else {
                    val firstAbs = at + run.firstSound
                    val lastAbs = at + run.lastSound
                    if (run.firstSound >= 0 && firstAbs < runTo && lastAbs >= runFrom) {
                        out += Run(LevelClass.SOUND, len, (maxOf(firstAbs, runFrom) - runFrom).coerceIn(0, len - 1), (minOf(lastAbs, runTo - 1) - runFrom).coerceIn(0, len - 1))
                    } else {
                        out += Run(LevelClass.DITHER, len)
                    }
                }
            }
            at += run.count
            if (at >= to) break
        }
        return out
    }

    /** True when any window of [channel] in the range is [level]. */
    fun has(channel: Int, level: LevelClass, fromWindow: Int, toWindow: Int): Boolean =
        runsIn(channel, fromWindow, toWindow).any { it.level == level }

    /**
     * True when every MEASURED window of [channel] in the range is [level] and at least one is measured. Gap windows are not measured
     * (G02-D2): they neither make the rest "all zero" false nor count as zero themselves.
     */
    fun allAre(channel: Int, level: LevelClass, fromWindow: Int, toWindow: Int): Boolean =
        runsIn(channel, fromWindow, toWindow).filter { it.level != LevelClass.GAP }.let { it.isNotEmpty() && it.all { run -> run.level == level } }

    /** Windows in the range that were a gap, on channel 0 (a gap is the same on every channel). */
    fun gapWindows(fromWindow: Int, toWindow: Int): Int =
        runsIn(0, fromWindow, toWindow).filter { it.level == LevelClass.GAP }.sumOf { it.count }

    /** Maximal ZERO stretches of [channel] in the range, as (startWindow, endWindowExclusive) pairs. */
    fun zeroStretches(channel: Int, fromWindow: Int, toWindow: Int): List<Pair<Int, Int>> {
        val out = ArrayList<Pair<Int, Int>>()
        var at = fromWindow.coerceAtLeast(0)
        for (run in runsIn(channel, fromWindow, toWindow)) {
            if (run.level == LevelClass.ZERO) {
                val last = out.lastOrNull()
                if (last != null && last.second == at) out[out.size - 1] = last.first to at + run.count else out += at to at + run.count
            }
            at += run.count
        }
        return out
    }

    /**
     * Windows at the end of the range in which EVERY channel is ZERO: the shortest trailing zero run of any channel, each found by
     * walking that channel's runs backwards once. O(runs), no per-window lookup.
     */
    fun trailingAllZeroWindows(fromWindow: Int, toWindow: Int): Int {
        val to = toWindow.coerceAtMost(windows)
        val from = fromWindow.coerceAtLeast(0)
        if (to <= from) return 0
        var shortest = to - from
        for (c in 0 until channels) {
            var trailing = 0
            var at = windows
            for (run in runs[c].asReversed()) {
                val runFrom = at - run.count
                if (runFrom >= to) { at = runFrom; continue }
                if (run.level != LevelClass.ZERO) break
                trailing += (minOf(at, to) - maxOf(runFrom, from)).coerceAtLeast(0)
                if (runFrom <= from) break
                at = runFrom
            }
            shortest = minOf(shortest, trailing)
            if (shortest == 0) return 0
        }
        return shortest
    }

    /** Longest trailing zero run of any one channel, in windows. */
    fun trailingAnyZeroWindows(): Int {
        var longest = 0
        for (c in 0 until channels) {
            val last = runs[c].lastOrNull() ?: continue
            if (last.level == LevelClass.ZERO) longest = maxOf(longest, last.count)
        }
        return longest
    }

    /** The same record marked as cut at the size cap (tests, and the builder's own cap). */
    fun markedTruncated(): CaptureLevelTrack = CaptureLevelTrack(channels, windows, runs, truncated = true)

    /** One line that survives the recorder-to-app hop; [parse] reads it back. */
    fun line(): String = encode(windows, truncated)

    private fun encode(upToWindows: Int, trunc: Boolean): String {
        return buildString {
            append(PREFIX).append(" ch=").append(channels).append(" w=").append(WINDOW_MS).append(" n=").append(upToWindows)
            for (c in 0 until channels) {
                append(" c").append(c).append('=')
                runsIn(c, 0, upToWindows).forEachIndexed { i, run ->
                    if (i > 0) append(',')
                    append(run.level.code).append(run.count)
                    if (run.level == LevelClass.SOUND) append(':').append(run.firstSound.coerceAtLeast(0)).append('-').append(run.lastSound.coerceAtLeast(0))
                }
            }
            if (trunc) append(" trunc=1")
        }
    }

    /**
     * A shorter copy that fits [maxChars] when written as a line, cut at a run boundary and flagged truncated, found in ONE pass:
     * the encoded length at each run boundary is accumulated per channel, the longest prefix that fits wins, and nothing is
     * encoded until the caller asks for the line. A record that already fits is returned as it is.
     */
    fun cappedTo(maxChars: Int): CaptureLevelTrack {
        if (estimatedLength() <= maxChars) return this
        val header = header0() + " trunc=1".length
        val boundaries = java.util.TreeSet<Int>()
        for (c in 0 until channels) { var at = 0; for (r in runs[c]) { at += r.count; boundaries += at } }
        val chars = IntArray(channels)
        val index = IntArray(channels)
        val consumed = IntArray(channels)
        var best = 0
        for (b in boundaries) {
            var total = header
            for (c in 0 until channels) {
                while (index[c] < runs[c].size && consumed[c] + runs[c][index[c]].count <= b) {
                    val run = runs[c][index[c]]
                    chars[c] += 1 + run.count.toString().length + (if (index[c] > 0) 1 else 0) +
                        (if (run.level == LevelClass.SOUND) 2 + run.firstSound.coerceAtLeast(0).toString().length + run.lastSound.coerceAtLeast(0).toString().length else 0)
                    consumed[c] += run.count
                    index[c]++
                }
                total += chars[c]
                val partial = b - consumed[c]
                if (partial > 0) total += 4 + partial.toString().length + 10
            }
            if (total <= maxChars) best = b else break
        }
        return CaptureLevelTrack(channels, best, List(channels) { runsIn(it, 0, best) }, truncated = true)
    }

    private fun estimatedLength(): Int =
        header0() + runs.sumOf { channel -> channel.sumOf { 2 + it.count.toString().length + (if (it.level == LevelClass.SOUND) 3 + it.firstSound.coerceAtLeast(0).toString().length + it.lastSound.coerceAtLeast(0).toString().length else 0) } } + (if (truncated) " trunc=1".length else 0)

    private fun header0(): Int = PREFIX.length + " ch=1 w=100 n=".length + windows.toString().length + channels * " cN=".length

    /**
     * Builds a track window by window, with all channels moving together. Stops adding once [MAX_RUNS] runs exist (the line could no
     * longer fit the cap) and marks the record cut; later windows are ignored, never stored. A window that continues a run only
     * bumps a counter.
     */
    class Builder(private val channels: Int) {
        private class MutableRun(var level: LevelClass, var count: Int, var firstSound: Int = -1, var lastSound: Int = -1)

        private val perChannel = List(channels) { ArrayList<MutableRun>() }
        private var windows = 0
        private var runTotal = 0
        private var cut = false

        /** What a window may merge with: zeros with zeros, a gap with a gap, sound and dither together. */
        private fun kind(level: LevelClass): Int = when (level) { LevelClass.ZERO -> 0; LevelClass.GAP -> 1; else -> 2 }

        /** Adds one window; [peaks] holds the loudest sample of each channel in it. */
        fun add(peaks: IntArray) = addLevels(List(channels) { LevelClass.of(peaks[it]) })

        /** Adds one window that was not measured (a gap), on every channel. */
        fun addGap() = addLevels(List(channels) { LevelClass.GAP })

        private fun addLevels(levels: List<LevelClass>) {
            if (cut) return
            var newRuns = 0
            for (c in 0 until channels) {
                val last = perChannel[c].lastOrNull()
                if (last == null || kind(last.level) != kind(levels[c])) newRuns++
            }
            if (runTotal + newRuns > MAX_RUNS) {
                cut = true
                return
            }
            runTotal += newRuns
            for (c in 0 until channels) {
                val level = levels[c]
                val list = perChannel[c]
                val last = list.lastOrNull()
                if (last != null && kind(last.level) == kind(level)) {
                    if (level == LevelClass.SOUND) {
                        last.level = LevelClass.SOUND
                        if (last.firstSound < 0) last.firstSound = last.count
                        last.lastSound = last.count
                    }
                    last.count++
                } else {
                    list += MutableRun(level, 1, if (level == LevelClass.SOUND) 0 else -1, if (level == LevelClass.SOUND) 0 else -1)
                }
            }
            windows++
        }

        fun build(): CaptureLevelTrack =
            CaptureLevelTrack(channels, windows, perChannel.map { runs -> runs.map { Run(it.level, it.count, it.firstSound, it.lastSound) } }, truncated = cut)
    }

    companion object {
        const val PREFIX = "levels2:"
        const val WINDOW_MS = 100

        /** About 9 chars a run (a sound run carries its first and last sound): more runs than this are not stored; [cappedTo] covers the rest. */
        const val MAX_RUNS = 64 * 1024 / 9


        /** What may cross the binder: 64 KB of line. */
        const val MAX_LINE_CHARS = 64 * 1024

        private val HEAD = Regex("""levels2: ch=(\d+) w=(\d+) n=(\d+)""")
        private val CHANNEL = Regex(""" c(\d+)=([ZDSG0-9,:-]*)""")

        /** The track in [text] (the recorder's diagnostics), or null when there is none or it is garbled. */
        fun parse(text: String?): CaptureLevelTrack? {
            val line = text?.lineSequence()?.firstOrNull { it.startsWith(PREFIX) } ?: return null
            val head = HEAD.find(line) ?: return null
            val (chS, wS, nS) = head.destructured
            val channels = chS.toIntOrNull()?.takeIf { it in 1..2 } ?: return null
            if (wS.toIntOrNull() != WINDOW_MS) return null
            val windows = nS.toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val byChannel = HashMap<Int, List<Run>>()
            for (m in CHANNEL.findAll(line)) {
                val index = m.groupValues[1].toIntOrNull() ?: return null
                val parsed = ArrayList<Run>()
                if (m.groupValues[2].isNotEmpty()) {
                    for (token in m.groupValues[2].split(',')) {
                        val level = token.firstOrNull()?.let { LevelClass.fromCode(it) } ?: return null
                        val body = token.drop(1).split(':')
                        val count = body[0].toIntOrNull()?.takeIf { it > 0 } ?: return null
                        // An older line has no range, or only a first index: the missing end is the run's end, erring toward sound.
                        val range = body.getOrNull(1)?.split('-')
                        val first = if (level == LevelClass.SOUND) range?.getOrNull(0)?.toIntOrNull()?.takeIf { it in 0 until count } ?: 0 else -1
                        val last = if (level == LevelClass.SOUND) range?.getOrNull(1)?.toIntOrNull()?.takeIf { it in first until count } ?: (count - 1) else -1
                        parsed += Run(level, count, first, last)
                    }
                }
                if (parsed.sumOf { it.count.toLong() } != windows.toLong()) return null
                byChannel[index] = parsed
            }
            if ((0 until channels).any { it !in byChannel }) return null
            return CaptureLevelTrack(channels, windows, List(channels) { byChannel.getValue(it) }, truncated = line.contains(" trunc=1"))
        }

        /** [text] without its levels2 line. */
        fun strip(text: String): String = text.lines().filterNot { it.startsWith(PREFIX) }.joinToString("\n").trim()
    }
}
