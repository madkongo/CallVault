/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * How loud a carrier capture was, per channel, measured on the PCM the capture already holds (review N28).
 *
 * Until now only the app-call capture knew whether it had heard anything; a carrier recording of pure digital
 * zeros was stored as "Verified". This is the same detector, [CaptureSilence.SILENCE_PEAK], on the carrier paths.
 * It runs in the read/encode loop of the direct capture (the recorder process) and of the handoff encoder (the
 * app), before the stereo downmix: one pass over bytes already in memory, no second decode of the file.
 *
 * Not thread-safe: the one loop that feeds it owns it.
 */
class CaptureLevelMeter(private val channels: Int, private val sampleRate: Int) {

    private var frames = 0L
    private var peak0 = 0
    private var peak1 = 0

    // Silent stretches after the first sound, judged on whole windows (a voice crosses zero all the time, so single
    // quiet samples say nothing): a window is silent when no sample on any channel rose above SILENCE_PEAK.
    private val windowFrames = maxOf(1, sampleRate * WINDOW_MILLIS / 1000)
    private var windowFilled = 0
    private var windowPeak = 0
    private var soundSeen = false
    private var silentWindowsNow = 0L
    private var longestSilentWindows = 0L

    /** Adds [length] bytes of interleaved little-endian PCM-16 from [pcm]. A trailing partial frame is ignored. */
    fun accept(pcm: ByteArray, length: Int) {
        val frameBytes = 2 * channels
        val whole = (minOf(length, pcm.size) / frameBytes) * frameBytes
        var i = 0
        while (i < whole) {
            val a = abs(pcm, i)
            if (a > peak0) peak0 = a
            var framePeak = a
            if (channels > 1) {
                val b = abs(pcm, i + 2)
                if (b > peak1) peak1 = b
                if (b > framePeak) framePeak = b
            }
            if (framePeak > windowPeak) windowPeak = framePeak
            if (++windowFilled >= windowFrames) closeWindow()
            i += frameBytes
        }
        frames += whole / frameBytes
    }

    fun levels(): CaptureLevels = CaptureLevels(
        channels = channels,
        millis = if (sampleRate > 0) frames * 1000L / sampleRate else 0L,
        peak0 = peak0,
        peak1 = if (channels > 1) peak1 else NO_CHANNEL,
        silentAfterSoundMs = longestSilentWindows * WINDOW_MILLIS,
    )

    private fun closeWindow() {
        if (windowPeak > CaptureSilence.SILENCE_PEAK) {
            soundSeen = true
            silentWindowsNow = 0
        } else if (soundSeen) {
            silentWindowsNow++
            if (silentWindowsNow > longestSilentWindows) longestSilentWindows = silentWindowsNow
        }
        windowFilled = 0
        windowPeak = 0
    }

    private fun abs(pcm: ByteArray, at: Int): Int {
        val sample = ((pcm[at].toInt() and 0xFF) or (pcm[at + 1].toInt() shl 8)).toShort().toInt()
        return if (sample < 0) -sample else sample
    }

    companion object {
        const val NO_CHANNEL = -1

        /** The length of one silence-judging window. */
        const val WINDOW_MILLIS = 100
    }
}

/**
 * What a capture measured: its length and the loudest sample on each channel ([CaptureLevelMeter.NO_CHANNEL] for a mono one),
 * and the longest stretch with nothing above [CaptureSilence.SILENCE_PEAK] AFTER the first sound ([silentAfterSoundMs], a
 * trailing stretch included; [NOT_MEASURED] from a recorder that does not measure it). Silence before the first sound is a
 * late answer or a ringing call, not a gap.
 */
data class CaptureLevels(val channels: Int, val millis: Long, val peak0: Int, val peak1: Int, val silentAfterSoundMs: Long = NOT_MEASURED) {

    /** The loudest sample on any channel. */
    val loudest: Int get() = maxOf(peak0, peak1)

    /** One line that survives the recorder-to-app hop and the always-on log; [parse] reads it back. */
    fun line(): String =
        "$PREFIX ch=$channels ms=$millis p0=$peak0 p1=$peak1" + if (silentAfterSoundMs >= 0) " gap=$silentAfterSoundMs" else ""

    companion object {
        const val NOT_MEASURED = -1L
        const val PREFIX = "capture levels:"
        private val PATTERN = Regex("""capture levels: ch=(\d+) ms=(\d+) p0=(\d+) p1=(-?\d+)(?: gap=(\d+))?""")

        /** The levels line inside [text] (the recorder's diagnostics), or null when there is none or it is garbled. */
        fun parse(text: String?): CaptureLevels? {
            val m = text?.let { PATTERN.find(it) } ?: return null
            val (ch, ms, p0, p1, gap) = m.destructured
            return runCatching {
                CaptureLevels(ch.toInt(), ms.toLong(), p0.toInt(), p1.toInt(), if (gap.isEmpty()) NOT_MEASURED else gap.toLong())
            }.getOrNull()
        }

        /** [text] without its levels line, so the rest can still be logged as the capture's health. */
        fun strip(text: String): String = text.lines().filterNot { it.startsWith(PREFIX) }.joinToString("\n").trim()
    }
}

/** The judgement of a finished carrier capture's [CaptureLevels]. */
object CaptureSilence {

    /**
     * A sample louder than this (of 32768) is sound. The same 100 the app-call capture uses for its far side, about
     * -50 dBFS: a silenced stream is EXACTLY zero, so this only guards against dither. Judged on the PEAK of the whole
     * call, never an average, so one syllable, a whisper (peaks in the hundreds to thousands) or a quiet far side is
     * enough: only a capture that never rose above noise-floor dither on any channel is called silent.
     */
    const val SILENCE_PEAK = 100

    /** Shorter captures are not judged: a call dropped after two seconds may legitimately hold nothing. */
    const val MIN_JUDGED_MILLIS = 5_000L

    enum class Verdict {
        /** Something was heard. */
        SOUND,

        /** Every channel stayed at or under [SILENCE_PEAK] for a judged length of time. */
        NOTHING_HEARD,

        /** Not measured (older recorder, scrcpy path) or too short to judge. Never read as silence. */
        UNKNOWN,

        /** Sound was heard, but a stretch of [PART_SILENT_MILLIS] or more after it was silent: not a clean recording. */
        PART_SILENT,
    }

    /**
     * How long a silent stretch after sound must last before the call is called part silent: 30 s, six times
     * [MIN_JUDGED_MILLIS]. Below [MIN_JUDGED_MILLIS] the project already says a stretch is too short to judge; real calls
     * hold pauses, a held line, a long listen on a mute, or a phone mic whose noise gate reads under [SILENCE_PEAK], so the
     * limit is set well above those. A capture that really loses a side (audio moved to another device, another app took the
     * stream) stays silent for the rest of the call, which is minutes, not seconds.
     */
    const val PART_SILENT_MILLIS = 6 * MIN_JUDGED_MILLIS

    /**
     * Whether the call had connected by the time its recording began. A carrier recording starts at off-hook, so an
     * outgoing call that only rang out or was rejected holds zeros and must not be called silent. An incoming call is
     * recorded from the answer; an outgoing one only when "record from answer" is on. Unknown direction: not connected.
     */
    fun connectedWhenRecorded(isOutgoing: Boolean?, recordedFromAnswer: Boolean): Boolean = when (isOutgoing) {
        null -> false
        false -> true
        true -> recordedFromAnswer
    }

    /** Silence is only [Verdict.NOTHING_HEARD] on a call that [callConnected]; sound is sound either way. */
    fun judge(levels: CaptureLevels?, callConnected: Boolean = true): Verdict = when {
        levels == null -> Verdict.UNKNOWN
        levels.millis < MIN_JUDGED_MILLIS -> Verdict.UNKNOWN
        levels.loudest > SILENCE_PEAK ->
            if (callConnected && levels.silentAfterSoundMs >= PART_SILENT_MILLIS) Verdict.PART_SILENT else Verdict.SOUND
        !callConnected -> Verdict.UNKNOWN
        else -> Verdict.NOTHING_HEARD
    }
}
