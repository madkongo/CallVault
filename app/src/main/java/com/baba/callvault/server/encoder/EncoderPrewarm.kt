/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.encoder

import android.media.MediaCodecList
import android.media.MediaFormat
import com.baba.callvault.server.EncoderLimits
import com.baba.callvault.server.StereoBitRate

/**
 * Pre-warms the codec list once when the recorder starts (BabApps #432, #327): the first call after a recorder boot used to
 * pay the MediaCodecList scan and the EncoderLimits reads (100-300 ms) between the answer and the first captured frame.
 * Only a warm-up: the order of the capture start does not change. Each step is independent; a failing one costs nothing.
 */
object EncoderPrewarm {
    private const val RATE = 48_000

    private val defaultSteps: List<() -> Unit> = listOf(
        { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos },
        { EncoderLimits.supportsFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, RATE, StereoBitRate.MONO) },
        { EncoderLimits.supportsFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, StereoBitRate.MONO) },
    )

    /** Runs every step once; returns how many completed. Never throws. */
    fun run(steps: List<() -> Unit> = defaultSteps): Int = steps.count { step -> runCatching { step() }.isSuccess }
}
