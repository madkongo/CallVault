package com.baba.callvault.server

/**
 * Loudness of the two call sides for the VoIP capture log lines.
 *
 * The 10-second "peak near/far" figure used to cover only the last 20 ms chunk on the far side
 * (the far peak was declared inside the per-chunk loop), so a window with plainly audible far
 * speech could log far=0. The window peaks here accumulate over every chunk until [takeWindow].
 *
 * [heard] and the first-second peaks are measured on the RAW far samples, exactly as before;
 * only the window figures use the aligned far samples that actually go into the mix.
 */
class SidePeaks(private val firstSecondFrames: Int) {
    data class Window(val near: Int, val far: Int, val farActivePercent: Int)

    /** True once any chunk's raw far peak exceeded the silence threshold; never resets. */
    var heard: Boolean = false
        private set
    var firstSecondNear: Int = 0
        private set
    var firstSecondFar: Int = 0
        private set

    /** Milliseconds of near-side audio above [NEAR_SPEECH_PEAK] over the whole call: did the user talk. */
    val nearSpeechMs: Long get() = nearSpeechFrames * 1000L / firstSecondFrames.coerceAtLeast(1)
    private var nearSpeechFrames = 0L

    companion object {
        const val NEAR_SPEECH_PEAK = 1_500
    }

    private var windowNear = 0
    private var windowFar = 0
    private var chunks = 0
    private var activeChunks = 0

    fun accept(near: ByteArray, far: ByteArray, farMix: ByteArray, atFrame: Long) {
        val nearPeak = peak(near)
        val farRawPeak = peak(far)
        val farMixPeak = peak(farMix)
        if (nearPeak > windowNear) windowNear = nearPeak
        if (farMixPeak > windowFar) windowFar = farMixPeak
        chunks++
        if (nearPeak > NEAR_SPEECH_PEAK) nearSpeechFrames += near.size / 2
        if (farMixPeak > CaptureSilence.SILENCE_PEAK) activeChunks++
        if (atFrame < firstSecondFrames) {
            if (nearPeak > firstSecondNear) firstSecondNear = nearPeak
            if (farRawPeak > firstSecondFar) firstSecondFar = farRawPeak
        }
        if (!heard && farRawPeak > CaptureSilence.SILENCE_PEAK) heard = true
    }

    /** The window's peaks and far activity, then a fresh window. [heard] is untouched. */
    fun takeWindow(): Window {
        val w = Window(windowNear, windowFar, if (chunks == 0) 0 else activeChunks * 100 / chunks)
        windowNear = 0
        windowFar = 0
        chunks = 0
        activeChunks = 0
        return w
    }

    private fun peak(pcm: ByteArray): Int {
        var max = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort().toInt()
            val a = if (s < 0) -s else s
            if (a > max) max = a
            i += 2
        }
        return max
    }
}
