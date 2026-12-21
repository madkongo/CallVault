/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.playback

import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.LoudnessEnhancer

/**
 * The sound effects one player's own audio session carries for its [PlaybackLevel] (BabApps #689). Playback only: the
 * effects sit on the app's MediaPlayer session and never on a file or a capture. Never throws: what could not be applied
 * comes back as an [EffectProblem], and the recording plays without that effect.
 */
interface PlaybackEffects {

    enum class Kind { BOOST, EVEN_OUT }

    /** [error] is why the effect could not be made or set; null when it exists but another app controls it. */
    data class EffectProblem(val kind: Kind, val error: Throwable?)

    /** Applies [level]: makes an effect the first time it is needed, sets it, and turns off what the level no longer wants. */
    fun apply(level: PlaybackLevel): List<EffectProblem>

    /** Frees every effect this object made. Safe to call twice. */
    fun release()
}

/**
 * [PlaybackEffects] over the platform's LoudnessEnhancer (the boost) and DynamicsProcessing (even out), on [sessionId].
 * Main thread, like the player that owns it. An effect that failed once stays failed for this player. The two never carry
 * the volume together: with even out on, the boost is off and the level is the compressor band's output gain; with even
 * out failed (or not in our control), the boost carries the level as if even out were off.
 */
class AndroidPlaybackEffects(private val sessionId: Int) : PlaybackEffects {

    private var boost: LoudnessEnhancer? = null
    private var evenOut: DynamicsProcessing? = null
    private var boostProblem: PlaybackEffects.EffectProblem? = null
    private var evenOutProblem: PlaybackEffects.EffectProblem? = null

    /** Even out first: when it is wanted but failed, the boost carries the level as if even out were off. */
    override fun apply(level: PlaybackLevel): List<PlaybackEffects.EffectProblem> {
        val evenOutFailed = applyEvenOut(level)
        val heard = if (evenOutFailed == null) level else level.copy(evenOut = false)
        return listOfNotNull(applyBoost(heard.boostMillibels), evenOutFailed)
    }

    /** The boost is on only above normal ([millibels] > 0); at or below normal it is off, or never made. */
    private fun applyBoost(millibels: Int): PlaybackEffects.EffectProblem? {
        val wanted = millibels > 0
        // A failed effect stays failed for this player, but it is a problem only while the level wants it (r1 L1).
        boostProblem?.let { return it.takeIf { wanted } }
        if (!wanted && boost == null) return null
        return try {
            val effect = boost ?: LoudnessEnhancer(checkedSession()).also { boost = it }
            if (!effect.hasControl()) return PlaybackEffects.EffectProblem(PlaybackEffects.Kind.BOOST, null)
            if (wanted) effect.setTargetGain(millibels)
            enable(effect, wanted)
            null
        } catch (e: RuntimeException) {
            runCatching { boost?.release() }
            boost = null
            PlaybackEffects.EffectProblem(PlaybackEffects.Kind.BOOST, e).also { boostProblem = it }
        }
    }

    /** Even out on [level]: made the first time it is wanted, its band's output gain set to the level's, then enabled. */
    private fun applyEvenOut(level: PlaybackLevel): PlaybackEffects.EffectProblem? {
        val on = level.evenOut
        evenOutProblem?.let { return it.takeIf { on } }
        if (!on && evenOut == null) return null
        return try {
            val gainDb = EvenOutConfig.postGainDb(level)
            val effect = evenOut ?: DynamicsProcessing(0, checkedSession(), EvenOutConfig.build(gainDb)).also { evenOut = it }
            if (!effect.hasControl()) return PlaybackEffects.EffectProblem(PlaybackEffects.Kind.EVEN_OUT, null)
            // A slider move changes only the gain; the setter throws on a refusal, which is caught and told like the others.
            if (on) effect.setMbcBandAllChannelsTo(0, EvenOutConfig.band(gainDb))
            enable(effect, on)
            null
        } catch (e: RuntimeException) {
            runCatching { evenOut?.release() }
            evenOut = null
            PlaybackEffects.EffectProblem(PlaybackEffects.Kind.EVEN_OUT, e).also { evenOutProblem = it }
        }
    }

    /** Turns [effect] on or off; a refusal is a failure like a throw (it is caught and told by the caller). */
    private fun enable(effect: AudioEffect, on: Boolean) {
        val status = effect.setEnabled(on)
        check(status == AudioEffect.SUCCESS) { "setEnabled refused ($status)" }
    }

    /** Session 0 is the whole phone's output mix: an effect is never put there. */
    private fun checkedSession(): Int {
        check(sessionId != 0) { "no audio session of our own" }
        return sessionId
    }

    override fun release() {
        runCatching { boost?.release() }
        runCatching { evenOut?.release() }
        boost = null
        evenOut = null
    }
}

/**
 * "Even out a quiet side": one full-band compressor and a limiter on each channel, channels not linked, so a quiet side
 * (or, on a mono file, a quiet speaker's turns) is raised toward the loud one. The numbers are chosen for speech, not
 * measured (design #689 D4, O1). The band's output gain also carries the volume level ([postGainDb]), after the
 * compression that would otherwise flatten it and before the limiter that keeps it from clipping.
 */
internal object EvenOutConfig {
    /**
     * The only variant Android's own Dynamics Processing effect can create. The OP12 (2026-12-21) refused the time
     * variant: "EffectDP: DynamicsProcessing variant 1 not available for creation", and the page said the phone could
     * not apply the setting.
     */
    internal const val VARIANT = DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION
    private const val CHANNELS = 2
    private const val FULL_BAND_HZ = 20_000f
    private const val ATTACK_MS = 10f
    private const val RELEASE_MS = 200f
    private const val RATIO = 4f
    private const val THRESHOLD_DB = -30f
    private const val KNEE_DB = 6f
    private const val GATE_OFF_DB = -90f
    private const val NO_EXPANSION = 1f
    internal const val MAKEUP_DB = 12f
    private const val LIMIT_ATTACK_MS = 1f
    private const val LIMIT_RELEASE_MS = 60f
    private const val LIMIT_RATIO = 10f
    private const val LIMIT_THRESHOLD_DB = -2f

    /** The compressor's output gain for [level]: the makeup gain plus the whole level ([PlaybackLevel.evenOutGainDb]). */
    fun postGainDb(level: PlaybackLevel): Float = MAKEUP_DB + level.evenOutGainDb

    /** The one full-band compressor band, with an output gain of [postGainDb] dB. */
    fun band(postGainDb: Float = MAKEUP_DB): DynamicsProcessing.MbcBand = DynamicsProcessing.MbcBand(
        true, FULL_BAND_HZ, ATTACK_MS, RELEASE_MS, RATIO, THRESHOLD_DB, KNEE_DB, GATE_OFF_DB, NO_EXPANSION, 0f, postGainDb,
    )

    fun build(postGainDb: Float = MAKEUP_DB): DynamicsProcessing.Config {
        val builder = DynamicsProcessing.Config.Builder(
            VARIANT, CHANNELS, false, 0, true, 1, false, 0, true,
        )
        for (channel in 0 until CHANNELS) {
            val mbc = DynamicsProcessing.Mbc(true, true, 1).apply { setBand(0, band(postGainDb)) }
            builder.setMbcByChannelIndex(channel, mbc)
            builder.setLimiterByChannelIndex(
                channel,
                DynamicsProcessing.Limiter(true, true, channel, LIMIT_ATTACK_MS, LIMIT_RELEASE_MS, LIMIT_RATIO, LIMIT_THRESHOLD_DB, 0f),
            )
        }
        return builder.build()
    }
}
