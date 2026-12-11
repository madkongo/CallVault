/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.encoder

import android.media.MediaCodec
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.server.EncoderLimits
import com.baba.callvault.server.StereoBitRate
import com.baba.callvault.server.StereoEncoder

/**
 * The one way every CallVault encoder is opened (BabApps #432, #266): the direct path's opener, extracted, so the handoff and
 * VoIP encoders stop using a bare createEncoderByType at the requested rate.
 *
 * 1. The rate is brought inside what the encoder advertises ([EncoderLimits.resolveBitRate]); stereo is lifted to the stereo
 *    floor ([StereoBitRate.requestedRate]).
 * 2. The codec is created BY NAME, so the encoder that runs is the one whose limits were read ([EncoderLimits.encoderNameFor]).
 * 3. A refused configure is retried once at the codec's own recommended rate (also floored for stereo): issue #28c, an AAC
 *    encoder that advertises a rate and then refuses it. A refused codec is released before the retry.
 * Throws when both are refused; the caller then records mono (stereo asked) or falls back to another path.
 */
object EncoderOpener {

    fun open(
        mime: String,
        sampleRate: Int,
        channels: Int,
        codec: ScrcpyAudioCodec?,
        bitRate: Int,
        maxInputSize: Int,
        warn: (String) -> Unit,
    ): MediaCodec {
        val asked = if (codec != null) StereoBitRate.requestedRate(codec, bitRate, channels) else bitRate
        val first = runCatching { EncoderLimits.resolveBitRate(mime, asked, sampleRate, channels) }.getOrDefault(asked)
        val fallback = codec?.let { StereoBitRate.requestedRate(it, it.defaultBitRate, channels) }
        val rates = listOfNotNull(first, fallback).distinct()
        val name = runCatching { EncoderLimits.encoderNameFor(mime, sampleRate, channels) }.getOrNull()
        var lastFailure: Throwable? = null
        for ((attempt, rate) in rates.withIndex()) {
            val created = runCatching { create(name, mime, StereoEncoder.format(mime, sampleRate, channels, rate, maxInputSize)) }
            created.getOrNull()?.let { opened ->
                if (attempt > 0) warn("Encoder ${name ?: mime} refused $first bps; recording at $rate bps (the codec's recommended rate) instead")
                return opened
            }
            lastFailure = created.exceptionOrNull()
            warn("Encoder ${name ?: mime} would not configure at $rate bps (ch=$channels): ${lastFailure?.javaClass?.simpleName}")
        }
        throw IllegalStateException("No encoder for $mime would configure at ${rates.joinToString(" or ")} bps (ch=$channels)", lastFailure)
    }

    /** Creates and configures one codec; a refused configure releases it (it is unusable) before the throw goes on. */
    private fun create(name: String?, mime: String, format: android.media.MediaFormat): MediaCodec {
        val c = if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createEncoderByType(mime)
        var configured = false
        try {
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            configured = true
            return c
        } finally {
            if (!configured) runCatching { c.release() }
        }
    }
}
