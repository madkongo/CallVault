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
class CaptureLevelMeter(
    private val channels: Int,
    private val sampleRate: Int,
    /** Told the current exact-zero run after every window (see [LiveCaptureZeroRun]); null in tests that do not need it. */
    private val liveZeroRun: ((Long) -> Unit)? = null,
    /** Told the current run of windows in which ANY channel is exact zero (after the first sound) after every window. */
    private val liveAnyZeroRun: ((Long) -> Unit)? = null,
    /**
     * Told each channel's own current run of exact-zero windows (ms; -1 for a channel that does not exist) after every window (G02-D3 §2.1). Unlike the
     * two runs above it counts from the stream's start: a far side that never sounded is a run, which is the Wi-Fi-call case. Null in a test that does not need it.
     */
    private val liveChannelRuns: ((Long, Long) -> Unit)? = null,
) {

    private var frames = 0L
    private var peak0 = 0
    private var peak1 = 0

    // The same windows, per channel, as the record the verdict reads (BabApps #432): one class per channel per 100 ms.
    private var windowPeak0 = 0
    private var windowPeak1 = 0
    private val trackBuilder = com.baba.callvault.services.recording.verdict.CaptureLevelTrack.Builder(channels.coerceIn(1, 2))
    private val windowPeaks = IntArray(channels.coerceIn(1, 2))
    private var anyZeroWindowsNow = 0L
    private var ch0ZeroWindows = 0L
    private var ch1ZeroWindows = 0L

    // Stretches of EXACT digital zeros (peak 0 on every channel; a mono capture is its own mix) after the first sound, judged
    // on whole windows. Only exact zeros: a held, muted or queued call is quiet but a lost capture is zeros (BabApps #416).
    private val windowFrames = maxOf(1, sampleRate * WINDOW_MILLIS / 1000)
    private var windowFilled = 0
    private var windowPeak = 0
    private var soundSeen = false
    private var zeroWindowsNow = 0L
    private var longestRecoveredZeroWindows = 0L

    /** Adds [length] bytes of interleaved little-endian PCM-16 from [pcm]. A trailing partial frame is ignored. */
    fun accept(pcm: ByteArray, length: Int) = accept(pcm, 0, length)

    /**
     * [frames] frames of a span that was NOT captured (G02-D2, a takeover's gap): the window they fall in is closed as a GAP window when the
     * gap fills at least half of it, else judged by the audio in it. Publishes no live zero run and starts or ends no run of zeros.
     */
    fun acceptGap(frames: Int) = addGapWindows(frames.toLong(), inFile = true)

    /**
     * [frames] frames of call time that are NOT in the file (BabApps #569 r7, design D3/D17): the same GAP-window rule as [acceptGap], but the
     * file length ([CaptureLevels.millis]) does not move, so the track says how much of the call is missing while the length stays the file's.
     */
    fun acceptSplice(frames: Long) = addGapWindows(frames, inFile = false)

    private fun addGapWindows(frames: Long, inFile: Boolean) {
        var left = frames
        while (left > 0L) {
            val n = minOf(left, (windowFrames - windowFilled).toLong()).toInt()
            windowFilled += n; windowGapFrames += n; left -= n
            if (inFile) this.frames += n
            if (windowFilled >= windowFrames) closeWindow()
        }
    }

    private var windowGapFrames = 0

    /** Like [accept], from [offset] in [pcm]. */
    fun accept(pcm: ByteArray, offset: Int, length: Int) {
        val frameBytes = 2 * channels
        val whole = (minOf(length, pcm.size - offset) / frameBytes) * frameBytes
        var i = offset
        val end = offset + whole
        while (i < end) {
            val a = abs(pcm, i)
            if (a > peak0) peak0 = a
            if (a > windowPeak0) windowPeak0 = a
            var framePeak = a
            if (channels > 1) {
                val b = abs(pcm, i + 2)
                if (b > peak1) peak1 = b
                if (b > windowPeak1) windowPeak1 = b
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
        trailingZeroMs = zeroWindowsNow * WINDOW_MILLIS,
        recoveredZeroMs = longestRecoveredZeroWindows * WINDOW_MILLIS,
        track = trackBuilder.build().cappedTo(com.baba.callvault.services.recording.verdict.CaptureLevelTrack.MAX_LINE_CHARS),
    )

    private fun closeWindow() {
        if (windowGapFrames * 2 >= windowFrames) {
            // A gap window: measured by nobody. It is a class of its own in the record, and it touches neither a run of zeros nor the live reads.
            trackBuilder.addGap()
            windowPeak0 = 0; windowPeak1 = 0; windowFilled = 0; windowPeak = 0; windowGapFrames = 0
            return
        }
        windowGapFrames = 0
        windowPeaks[0] = windowPeak0
        if (channels > 1) windowPeaks[1] = windowPeak1
        trackBuilder.add(windowPeaks)
        // A window in which ANY channel is exact zero, after the first sound on any channel (BabApps #432).
        val anyChannelZero = windowPeak0 == 0 || (channels > 1 && windowPeak1 == 0)
        if (windowPeak > CaptureSilence.SILENCE_PEAK) soundSeen = true
        anyZeroWindowsNow = if (soundSeen && anyChannelZero) anyZeroWindowsNow + 1 else 0
        ch0ZeroWindows = if (windowPeak0 == 0) ch0ZeroWindows + 1 else 0
        if (channels > 1) ch1ZeroWindows = if (windowPeak1 == 0) ch1ZeroWindows + 1 else 0
        windowPeak0 = 0
        windowPeak1 = 0
        if (windowPeak > CaptureSilence.SILENCE_PEAK) {
            soundSeen = true
            // A stretch that ended with sound coming back is a recovered one: logged, never a verdict.
            if (zeroWindowsNow > longestRecoveredZeroWindows) longestRecoveredZeroWindows = zeroWindowsNow
            zeroWindowsNow = 0
        } else if (soundSeen) {
            if (windowPeak == 0) zeroWindowsNow++
            else {
                // Dither or a faint signal: not a lost capture.
                if (zeroWindowsNow > longestRecoveredZeroWindows) longestRecoveredZeroWindows = zeroWindowsNow
                zeroWindowsNow = 0
            }
        }
        windowFilled = 0
        windowPeak = 0
        liveZeroRun?.invoke(zeroWindowsNow * WINDOW_MILLIS)
        liveAnyZeroRun?.invoke(anyZeroWindowsNow * WINDOW_MILLIS)
        liveChannelRuns?.invoke(ch0ZeroWindows * WINDOW_MILLIS, if (channels > 1) ch1ZeroWindows * WINDOW_MILLIS else -1L)
    }

    private fun abs(pcm: ByteArray, at: Int): Int {
        val sample = ((pcm[at].toInt() and 0xFF) or (pcm[at + 1].toInt() shl 8)).toShort().toInt()
        return if (sample < 0) -sample else sample
    }

    companion object {
        const val NO_CHANNEL = -1

        /** The length of one silence-judging window. */
        const val WINDOW_MILLIS = 100

        /**
         * The meter of one capture, wired to [liveRun] the same way in EVERY capture path (the direct session and the handoff encoder): the all-zero run, the any-zero run and each
         * channel's own run. The Wi-Fi-call route reads the per-channel runs, so a path that left them out would never switch (G02-D3 r5 H2).
         */
        fun forLiveRun(channels: Int, sampleRate: Int, liveRun: LiveCaptureZeroRun.Session) =
            CaptureLevelMeter(channels, sampleRate, liveRun::publish, liveRun::publishAny, liveRun::publishChannels)
    }
}

/**
 * What a capture measured: its length and the loudest sample on each channel ([CaptureLevelMeter.NO_CHANNEL] for a mono one),
 * and two facts about exact digital zeros after the first sound: [trailingZeroMs], the stretch of zeros that runs to the END
 * of the capture (the audio was lost and never came back), and [recoveredZeroMs], the longest stretch that ended with sound
 * (logged only). Both are [NOT_MEASURED] from a recorder that does not measure them.
 */
data class CaptureLevels(val channels: Int, val millis: Long, val peak0: Int, val peak1: Int,
    val trailingZeroMs: Long = NOT_MEASURED, val recoveredZeroMs: Long = NOT_MEASURED,
    /** What every 100 ms window of every channel sounded like; null from a recorder that does not send it. */
    val track: com.baba.callvault.services.recording.verdict.CaptureLevelTrack? = null,
    /**
     * Measured from a DECODED lossy file (the scrcpy fallback's post-call decode, BabApps #432 §2e), not from the captured PCM: a
     * codec may turn digital silence into faint noise and adds priming, so only "heard" or "no sound" may be read from it.
     */
    val lossy: Boolean = false,
    /** In-process handoff only. Each range covers one resumed capture in the existing level track. */
    val retryWindows: List<IntRange> = emptyList(),
    /** Diagnostics only, after any stereo encoder fallback. Absent on older hosts. */
    val encodeChannels: Int? = null) {

    /** The loudest sample on any channel. */
    val loudest: Int get() = maxOf(peak0, peak1)

    /** One line that survives the recorder-to-app hop and the always-on log; [parse] reads it back. */
    fun line(): String =
        "$PREFIX ch=$channels ms=$millis p0=$peak0 p1=$peak1" +
            (if (trailingZeroMs >= 0) " tail0=$trailingZeroMs" else "") + (if (recoveredZeroMs >= 0) " gap0=$recoveredZeroMs" else "")

    companion object {
        const val NOT_MEASURED = -1L
        const val PREFIX = "capture levels:"
        private val PATTERN = Regex("""capture levels: ch=(\d+) ms=(\d+) p0=(\d+) p1=(-?\d+)(?: tail0=(\d+))?(?: gap0=(\d+))?(?: encodeCh=([12]))?""")

        /** The levels line inside [text] (the recorder's diagnostics), or null when there is none or it is garbled. */
        fun parse(text: String?): CaptureLevels? {
            val m = text?.let { PATTERN.find(it) } ?: return null
            val (ch, ms, p0, p1, tail, gap) = m.destructured
            return runCatching {
                CaptureLevels(
                    ch.toInt(), ms.toLong(), p0.toInt(), p1.toInt(),
                    if (tail.isEmpty()) NOT_MEASURED else tail.toLong(), if (gap.isEmpty()) NOT_MEASURED else gap.toLong(),
                    track = com.baba.callvault.services.recording.verdict.CaptureLevelTrack.parse(text),
                    encodeChannels = m.groupValues[7].toIntOrNull(),
                )
            }.getOrNull()
        }

        /** [text] without its levels line and its per-channel record, so the rest can still be logged as the capture's health. */
        fun strip(text: String): String = text.lines()
            .filterNot { it.startsWith(PREFIX) || it.startsWith(com.baba.callvault.services.recording.verdict.CaptureLevelTrack.PREFIX) }
            .joinToString("\n").trim()

        /** What the recorder sends: the old levels line, then the per-channel record (older apps read the first and ignore the second). */
        fun wireText(levels: CaptureLevels): String = listOfNotNull(
            levels.line() + (levels.encodeChannels?.let { " encodeCh=$it" } ?: ""), levels.track?.line()
        ).joinToString("\n")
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

        /** Sound was heard, then exact zeros ran to the end of the call for [PART_SILENT_MILLIS] or 20% of it, and no mute or hold explains it. */
        PART_SILENT,
    }

    /**
     * The shortest stretch of exact zeros at the END of a call that can be called "part silent": 30 s, six times
     * [MIN_JUDGED_MILLIS], and never less than [PART_SILENT_SHARE_PERCENT] of the call. A call that went silent and never came
     * back stays zero for the rest of the call; pauses, holds, mutes and queues are excluded separately (see [judge]).
     */
    const val PART_SILENT_MILLIS = 6 * MIN_JUDGED_MILLIS

    /** The zero tail must also be at least this share of the whole call. */
    const val PART_SILENT_SHARE_PERCENT = 20

    /** Slack when comparing a mute or hold sample with the start of the zero tail (samples are seconds apart). */
    const val EXCLUDED_SAMPLE_SLACK_MS = 6_000L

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

    /** What the mute and hold samples say about a zero tail. */
    enum class TailCheck {
        /** A mute or a hold fell inside the tail: it is the user's or the other side's. */
        EXPLAINED,

        /** The hold state could not be read inside the tail (or at all): never called part silent. */
        HOLD_UNKNOWN,

        /** Every hold read in the tail said "not held" and no mute was seen: a lost capture. */
        CLEAR,
    }

    /**
     * Whether a mute or a hold explains the zero tail. Times are elapsed-realtime ms (-1 = never); [callStartElapsedMs] < 0 is
     * unknown. The tail counts only if it was positively checked: a successful "not held" read inside it, no unknown read
     * inside it, and a recorder that reports the zero run at all ([zeroRunSupported]).
     */
    fun tailCheck(
        levels: CaptureLevels,
        callStartElapsedMs: Long,
        mutedOrHeldAtMs: Long,
        holdUnknownAtMs: Long,
        holdKnownNotHeldAtMs: Long,
        zeroRunSupported: Boolean = true,
    ): TailCheck {
        if (!zeroRunSupported || callStartElapsedMs < 0) return TailCheck.HOLD_UNKNOWN
        val tailStart = callStartElapsedMs + levels.millis - levels.trailingZeroMs - EXCLUDED_SAMPLE_SLACK_MS
        return when {
            mutedOrHeldAtMs >= 0 && mutedOrHeldAtMs >= tailStart -> TailCheck.EXPLAINED
            holdUnknownAtMs >= 0 && holdUnknownAtMs >= tailStart -> TailCheck.HOLD_UNKNOWN
            holdKnownNotHeldAtMs < 0 || holdKnownNotHeldAtMs < tailStart -> TailCheck.HOLD_UNKNOWN
            else -> TailCheck.CLEAR
        }
    }

    /** The zero tail is long enough to be called part silent, before any mute or hold is considered. */
    fun isLongZeroTail(levels: CaptureLevels): Boolean =
        levels.trailingZeroMs >= maxOf(PART_SILENT_MILLIS, levels.millis * PART_SILENT_SHARE_PERCENT / 100)

    /** Silence is only [Verdict.NOTHING_HEARD] on a call that [callConnected]; sound is sound either way. */
    fun judge(levels: CaptureLevels?, callConnected: Boolean = true, tailExplained: Boolean = false): Verdict = when {
        levels == null -> Verdict.UNKNOWN
        levels.millis < MIN_JUDGED_MILLIS -> Verdict.UNKNOWN
        levels.loudest > SILENCE_PEAK ->
            if (callConnected && !tailExplained && isLongZeroTail(levels)) {
                Verdict.PART_SILENT
            } else {
                Verdict.SOUND
            }
        !callConnected -> Verdict.UNKNOWN
        else -> Verdict.NOTHING_HEARD
    }
}
