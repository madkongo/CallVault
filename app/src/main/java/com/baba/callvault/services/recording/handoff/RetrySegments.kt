package com.baba.callvault.services.recording.handoff

import com.baba.callvault.server.CaptureLevelMeter
import com.baba.callvault.server.CaptureLevels

/** One encoder's pipe offsets. The drain writes boundaries before resuming, the encoder reads at EOF.
 * Native statistics count staged bytes. Subtract the unwritten tail, or count actual converted output.
 * Exclude a mixed level window at either edge so earlier speech cannot cover a lost voice.
 */
internal class RetrySegments(rate: Int, channels: Int) {
    private val windowBytes = maxOf(1, rate * CaptureLevelMeter.WINDOW_MILLIS / 1000) * channels * 2
    private var bytes = 0L
    @Volatile private var start: Int? = null
    private val complete = mutableListOf<IntRange>()

    fun next(outputBytes: Long, retried: Boolean) {
        bytes += outputBytes.coerceAtLeast(0)
        start?.let { complete += it until (bytes / windowBytes).toInt() }
        start = if (retried) ((bytes + windowBytes - 1) / windowBytes).toInt() else null
    }

    fun attach(levels: CaptureLevels): CaptureLevels {
        if (start == null && complete.isEmpty()) return levels
        val last = start?.let { it until (levels.track?.windows ?: 0) }
        return levels.copy(retryWindows = complete + listOfNotNull(last))
    }
}
