/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

import com.baba.callvault.server.speakers.StereoSeparation

/** How a capture's channels relate (G02-D2, design §3.5a). UNKNOWN is never read as "mixed is fine" or as "separated". */
enum class CaptureShape { SEPARATED, MIXED, MONO, UNKNOWN }

/** Where the shape part 2 is held to came from (`CONT_SHAPE_REF`). */
enum class ShapeSource { PART1, STORED, NONE }

/** The shape part 2 is held to, and where it came from; [shape] is never UNKNOWN (that is [ShapeSource.NONE]). */
data class ShapeReference(val shape: CaptureShape, val source: ShapeSource) {
    companion object {
        val NONE = ShapeReference(CaptureShape.UNKNOWN, ShapeSource.NONE)

        /**
         * Part 1's own audio first; then the phone's last known shape when its route class and build fingerprint match this call; else
         * none, and part 2 is judged alone by the whole-call rule (design §3.5a). UNKNOWN is never a reference.
         */
        fun choose(part1: CaptureShape, stored: StoredShape?, routeClass: RouteClass?, fingerprintHash: String): ShapeReference = when {
            part1 != CaptureShape.UNKNOWN -> ShapeReference(part1, ShapeSource.PART1)
            stored != null && stored.shape != CaptureShape.UNKNOWN && routeClass != null && stored.routeClass == routeClass && stored.fingerprintHash == fingerprintHash ->
                ShapeReference(stored.shape, ShapeSource.STORED)
            else -> NONE
        }
    }
}

/** BUILTIN, BLUETOOTH or WIRED, from the call route the service already records. */
enum class RouteClass { BUILTIN, BLUETOOTH, WIRED }

/**
 * The shape last measured on this phone for a carrier VOICE_CALL recording (`capture_shape_voice_call` in SetupHealthStore). One string,
 * `shape|route|fingerprintHash|atMillis`; anything that does not parse is no stored shape. Only a shape that was not UNKNOWN is stored.
 */
data class StoredShape(val shape: CaptureShape, val routeClass: RouteClass, val fingerprintHash: String, val atMillis: Long) {
    fun encode(): String = "${shape.name}|${routeClass.name}|$fingerprintHash|$atMillis"

    companion object {
        const val KEY = "capture_shape_voice_call"

        fun parse(text: String?): StoredShape? {
            val p = text?.split('|') ?: return null
            if (p.size != 4) return null
            val shape = CaptureShape.entries.firstOrNull { it.name == p[0] } ?: return null
            val route = RouteClass.entries.firstOrNull { it.name == p[1] } ?: return null
            val at = p[3].toLongOrNull() ?: return null
            if (shape == CaptureShape.UNKNOWN || p[2].isEmpty() || p[2].length > 64) return null
            return StoredShape(shape, route, p[2], at)
        }

        /** The value to store for a finished recording of [shape], or null when it must not be stored (UNKNOWN). */
        fun forFinish(shape: CaptureShape, routeClass: RouteClass, fingerprintHash: String, atMillis: Long): StoredShape? =
            if (shape == CaptureShape.UNKNOWN) null else StoredShape(shape, routeClass, fingerprintHash, atMillis)
    }
}

/**
 * Measures the shape of a capture from its own PCM, before any downmix (design §3.5a): it is fed in the encoder beside the level meter
 * and in the relay for part 2. A mono capture is MONO. For two channels, 100 ms windows are classified: only windows with SOUND on some
 * channel count, and only while the caller says the window may count (mute and hold read clear). Two tests combine: the 6 dB rule
 * of [StereoSeparation] over the counted energy, and a bit-identical test (L == R on every frame of a window).
 *
 * **Raw PCM only (coordinator 2026-12-03).** The identical test is run on the capture's own PCM (the encoder's input, the relay's stream), never on a decoded
 * file: the Opus files of cv-a11/a12 decode to 94 to 96 % identical frames for a source that is 100 % duplicated, which is codec noise and says nothing.
 *
 * Not thread-safe: the one loop that feeds it owns it. The aggregate is read by [shape] after (or between) windows.
 */
class CaptureShapeMeter(private val channels: Int, private val sampleRate: Int) {
    private val windowFrames = maxOf(1, sampleRate * TakeoverThresholds.WINDOW_MS / 1000)
    private var filled = 0
    private var peakL = 0
    private var peakR = 0
    private var identical = true
    private var midSq = 0.0
    private var sideSq = 0.0
    private var windowCounts = true

    /** Windows that counted (sound on some channel, readable mute and hold). */
    var countedWindows = 0
        private set
    var identicalWindows = 0
        private set
    private var totalMidSq = 0.0
    private var totalSideSq = 0.0
    private var totalFrames = 0L

    /**
     * Adds whole frames of interleaved little-endian PCM-16. [counting] says whether the windows this call finishes may count; the
     * caller reads mute and hold on change, never per call.
     */
    fun accept(pcm: ByteArray, length: Int, counting: Boolean) = accept(pcm, 0, length, counting)

    /** Like [accept], from [offset] in [pcm]. */
    fun accept(pcm: ByteArray, offset: Int, length: Int, counting: Boolean) {
        if (channels != 2) return
        val frameBytes = 4
        val whole = (minOf(length, pcm.size - offset) / frameBytes) * frameBytes
        var i = offset
        val end = offset + whole
        while (i < end) {
            val l = sample(pcm, i); val r = sample(pcm, i + 2)
            val al = if (l < 0) -l else l; val ar = if (r < 0) -r else r
            if (al > peakL) peakL = al
            if (ar > peakR) peakR = ar
            if (l != r) identical = false
            val mid = (l + r) / 2.0; val side = (l - r) / 2.0
            midSq += mid * mid; sideSq += side * side
            if (!counting) windowCounts = false
            if (++filled >= windowFrames) closeWindow()
            i += frameBytes
        }
    }

    private fun closeWindow() {
        val sound = peakL > TakeoverThresholds.SOUND_PEAK || peakR > TakeoverThresholds.SOUND_PEAK
        if (sound && windowCounts) {
            countedWindows++
            if (identical) identicalWindows++
            totalMidSq += midSq; totalSideSq += sideSq; totalFrames += filled
        }
        filled = 0; peakL = 0; peakR = 0; identical = true; midSq = 0.0; sideSq = 0.0; windowCounts = true
    }

    /** Counted sound so far, in ms. */
    val countedMs: Long get() = countedWindows.toLong() * TakeoverThresholds.WINDOW_MS

    /** Clears the aggregate (the gate re-arms at a restore). */
    fun reset() {
        countedWindows = 0; identicalWindows = 0; totalMidSq = 0.0; totalSideSq = 0.0; totalFrames = 0L
        filled = 0; peakL = 0; peakR = 0; identical = true; midSq = 0.0; sideSq = 0.0; windowCounts = true
    }

    /** The identical share of the counted windows, in percent (0 with none). */
    val identicalPercent: Int get() = if (countedWindows == 0) 0 else (identicalWindows * 100L / countedWindows).toInt()

    fun shape(): CaptureShape {
        if (channels == 1) return CaptureShape.MONO
        if (channels != 2) return CaptureShape.UNKNOWN
        if (countedMs < TakeoverThresholds.SHAPE_MIN_SOUND_MS) return CaptureShape.UNKNOWN
        if (identicalPercent >= TakeoverThresholds.IDENTICAL_PERCENT) return CaptureShape.MIXED
        val full = 32768.0
        val midDb = StereoSeparation.dbOf(Math.sqrt(totalMidSq / totalFrames) / full)
        val sideDb = StereoSeparation.dbOf(Math.sqrt(totalSideSq / totalFrames) / full)
        return when (StereoSeparation.of(midDb, sideDb)) {
            StereoSeparation.SEPARATED -> CaptureShape.SEPARATED
            StereoSeparation.MIXED -> CaptureShape.MIXED
            StereoSeparation.UNKNOWN -> CaptureShape.UNKNOWN
        }
    }

    private fun sample(b: ByteArray, at: Int): Int = ((b[at].toInt() and 0xFF) or (b[at + 1].toInt() shl 8)).toShort().toInt()
}
