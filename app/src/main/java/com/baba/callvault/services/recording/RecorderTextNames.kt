/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.BypassedAudioRecord
import com.baba.callvault.server.DirectAudioRecorderSession
import com.baba.callvault.server.HostAudioRecord
import com.baba.callvault.server.RecorderSession
import com.baba.callvault.server.VoipCaptureSession
import com.baba.callvault.server.encoder.EncoderOpener
import com.baba.callvault.server.encoder.EncoderPump
import com.baba.callvault.server.encoder.MediaEncoderIo
import kotlin.reflect.KClass

/**
 * The closed sets the recorder's own text names (BabApps #484 R2 round 2, review G12B2R2-R1-G-H1 and M1). Each is built from the
 * framework's or our own constants, so a name that is not in a set is `UNRECOGNISED` (or, for a class, `unrecognised` with a count),
 * never printed as read. Nothing here loads a class by name or reflects.
 */
internal enum class AudioSourceName { DEFAULT, MIC, VOICE_UPLINK, VOICE_DOWNLINK, VOICE_CALL, CAMCORDER, VOICE_RECOGNITION, VOICE_COMMUNICATION, REMOTE_SUBMIX, UNPROCESSED, VOICE_PERFORMANCE, ECHO_REFERENCE, RADIO_TUNER, HOTWORD, ULTRASOUND, UNRECOGNISED }

/** `AudioAttributes.USAGE_*` without the prefix, as the owners line printed them. */
internal enum class AudioUsageName {
    UNKNOWN, MEDIA, VOICE_COMMUNICATION, VOICE_COMMUNICATION_SIGNALLING, ALARM, NOTIFICATION, NOTIFICATION_RINGTONE,
    NOTIFICATION_COMMUNICATION_REQUEST, NOTIFICATION_COMMUNICATION_INSTANT, NOTIFICATION_COMMUNICATION_DELAYED, NOTIFICATION_EVENT,
    ASSISTANCE_ACCESSIBILITY, ASSISTANCE_NAVIGATION_GUIDANCE, ASSISTANCE_SONIFICATION, GAME, ASSISTANT, CALL_ASSISTANT,
    EMERGENCY, SAFETY, VEHICLE_STATUS, ANNOUNCEMENT, UNRECOGNISED,
}

/** `AudioAttributes.CONTENT_TYPE_*` without the prefix. */
internal enum class AudioContentName { UNKNOWN, SPEECH, MUSIC, MOVIE, SONIFICATION, ULTRASOUND, UNRECOGNISED }

/** `AudioRecord`'s own read error constants (CaptureFaultLines.codeName). */
internal enum class ReadErrorName { ERROR, BAD_VALUE, INVALID_OPERATION, DEAD_OBJECT }

/** The two sides of a VoIP capture, as the recorder's lines write them. */
internal enum class CaptureSide { near, far }

/** The `AudioRecord` fields the constructor-free rebuild looks for (BypassedAudioRecord). */
internal enum class ChannelField { mChannelMasks, mChannelCount, mChannelMask }

/** FinishLine's states. */
internal enum class FinishStateName { FINALISED, UNFINALISED, FAILED }

internal object RecorderTextNames {
    private fun <E : Enum<E>> table(all: Array<E>): Map<String, E> = all.associateBy { it.name }

    private val sources = table(AudioSourceName.entries.toTypedArray())
    private val usages = table(AudioUsageName.entries.toTypedArray())
    private val contents = table(AudioContentName.entries.toTypedArray())
    private val readErrors = table(ReadErrorName.entries.toTypedArray())
    private val sides = table(CaptureSide.entries.toTypedArray())
    private val fields = table(ChannelField.entries.toTypedArray())

    fun source(name: String): AudioSourceName = sources[name.removePrefix("AUDIO_SOURCE_")] ?: AudioSourceName.UNRECOGNISED
    fun usage(name: String): AudioUsageName = usages[name.removePrefix("USAGE_")] ?: AudioUsageName.UNRECOGNISED
    fun content(name: String): AudioContentName = contents[name.removePrefix("CONTENT_TYPE_")] ?: AudioContentName.UNRECOGNISED
    fun readError(name: String): ReadErrorName? = readErrors[name]
    fun side(name: String): CaptureSide? = sides[name]
    fun channelField(name: String): ChannelField? = fields[name]

    /** Our recorder classes a failure's first frame can name, keyed as FailureText prints them (after the last dot). */
    private val frameClasses: List<KClass<*>> = listOf(
        VoipCaptureSession::class, DirectAudioRecorderSession::class, RecorderSession::class, HostAudioRecord::class,
        BypassedAudioRecord::class, EncoderOpener::class, EncoderPump::class, MediaEncoderIo::class,
    )
    private val frames: Map<String, KClass<*>> = frameClasses.associateBy { it.java.name.substringAfterLast('.') }

    fun frameClass(name: String): KClass<*>? = frames[name]
}
