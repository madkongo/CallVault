/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.scrcpy

import com.baba.callvault.utils.safelog.LogKeyed
import android.media.MediaFormat
import android.media.MediaMuxer
import com.baba.callvault.R
import com.baba.callvault.services.recording.RecordingForegroundService

/**
 * Recommended bit rate (bps) for voice/call recording: 24 kbps is plenty for intelligible speech,
 * and going higher only inflates file size. Used as the Opus default and flagged "Recommended" in the
 * bit-rate picker. Top-level (not in the companion) so it can be referenced from an enum entry
 * initializer below.
 */
const val RECOMMENDED_AUDIO_BIT_RATE = 24000

/**
 * The bit rates offered to the user, everywhere they are offered.
 *
 * ONE list, because two drifted: the wizard's omitted [RECOMMENDED_AUDIO_BIT_RATE] while Settings'
 * included it. Since a dropdown falls back to its first entry when the stored value is absent, the
 * wizard displayed **8 kbps** for a setting that was actually 24 — and touching the field wrote that
 * 8 back, quietly downgrading every recording that followed. Found on a fresh install, 2026-07-30.
 */
val AUDIO_BIT_RATE_OPTIONS = listOf(8000, 16000, RECOMMENDED_AUDIO_BIT_RATE, 32000, 64000, 128000)

/**
 * The audio codecs supported by scrcpy-server, each carrying all container metadata needed
 * by [ScrcpyAudioMuxer] and [RecordingForegroundService].
 *
 * FourCC values and MIME types mirror AudioCodec.java in scrcpy-server:
 *   https://github.com/Genymobile/scrcpy/blob/master/server/src/main/java/com/genymobile/scrcpy/audio/AudioCodec.java
 *
 * @property cliKey             Value passed to scrcpy-server's `audio_codec=` argument.
 * @property codecFourCC        4-byte identifier sent in the stream header (big-endian uint32).
 * @property defaultBitRate     Recommended bit rate in bps when no preference is stored.
 * @property outputFormat       [MediaMuxer.OutputFormat] constant for the output container.
 * @property mimeType           MIME type for SAF file creation.
 * @property containerExtension Output file extension including the dot (e.g. ".ogg").
 * @property titleResId         String resource for the Settings dropdown label.
 */
enum class ScrcpyAudioCodec(
    val cliKey: String,
    val codecFourCC: Int,
    val defaultBitRate: Int,
    val outputFormat: Int,
    val mimeType: String,
    val containerExtension: String,
    val titleResId: Int
) : LogKeyed {

    /**
     * Opus codec — preferred for call recording because it delivers intelligible voice quality
     * at very low bit rates. We default to [RECOMMENDED_AUDIO_BIT_RATE] (24 kbps): for voice/call audio
     * higher bit rates add size without audible benefit, and lower ones aren't worth it.
     * Recordings are stored in an OGG container ([MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG],
     * available since Android 10 / API 29).
     *
     * FourCC: ASCII "opus" = 0x6F707573.
     */
    OPUS(
        cliKey             = "opus",
        codecFourCC        = 0x6F707573,
        defaultBitRate     = RECOMMENDED_AUDIO_BIT_RATE,
        outputFormat       = MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG,
        mimeType           = MediaFormat.MIMETYPE_AUDIO_OPUS,
        containerExtension = ".ogg",
        titleResId         = R.string.audio_codec_opus
    ),

    /**
     * AAC codec — widely compatible, but requires higher bit rates than Opus for equivalent
     * voice quality (typically 32 kbps). Recordings are saved in an MPEG-4 (M4A) container.
     *
     * FourCC: ASCII "\0aac" = 0x00616163.
     */
    AAC(
        cliKey             = "aac",
        codecFourCC        = 0x00616163,
        defaultBitRate     = 32000,
        outputFormat       = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
        mimeType           = MediaFormat.MIMETYPE_AUDIO_AAC,
        containerExtension = ".m4a",
        titleResId         = R.string.audio_codec_aac
    );

    /** A call-end line prints the codec by its CLI key (BabApps #484 F0c). */
    override val logKey: String get() = cliKey

    companion object {
        /**
         * Returns the [ScrcpyAudioCodec] whose [cliKey] matches [key].
         *
         * @throws IllegalArgumentException if no matching entry is found.
         * @param key The raw codec key string stored in preferences (e.g. "opus" or "aac").
         * @return The matching [ScrcpyAudioCodec], or throws an error if no match is found.
         */
        fun fromKey(key: String): ScrcpyAudioCodec =
            entries.firstOrNull { it.cliKey == key } ?: throw IllegalArgumentException("Unknown ScrcpyAudioCodec key: $key")

        /**
         * Returns the [ScrcpyAudioCodec] whose [codecFourCC] matches [fourCC].
         *
         * @throws IllegalArgumentException if no matching entry is found.
         * @param fourCC The 4-byte codec identifier read from the scrcpy stream header.
         * @return The matching [ScrcpyAudioCodec], or throws an error if no match is found.
         */
        fun fromFourCC(fourCC: Int): ScrcpyAudioCodec =
            entries.firstOrNull { it.codecFourCC == fourCC } ?: throw IllegalArgumentException("Unknown ScrcpyAudioCodec fourCC: $fourCC")
    }
}
