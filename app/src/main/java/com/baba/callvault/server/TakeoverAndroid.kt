/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.integrations.scrcpy.androidAudioSourceForKey
import com.baba.callvault.services.recording.handoff.HandoffSource
import com.baba.callvault.utils.AppLogger

/** An [AudioRecord] as a [TakeoverRecord]; its release writes the outcome to the capture ledger. */
internal class AudioRecordTakeoverRecord(private val record: AudioRecord, private val auditId: Int) : TakeoverRecord {
    override val audioSessionId: Int get() = record.audioSessionId
    override val bufferSizeInFrames: Int get() = record.bufferSizeInFrames

    override fun read(buffer: ByteArray, offset: Int, size: Int): Int = record.read(buffer, offset, size)

    override fun timestamp(): TakeoverTimestamp? {
        val ts = AudioTimestamp()
        val status = runCatching { record.getTimestamp(ts, AudioTimestamp.TIMEBASE_BOOTTIME) }.getOrDefault(AudioRecord.ERROR)
        return if (status == AudioRecord.SUCCESS) TakeoverTimestamp(ts.framePosition, ts.nanoTime) else null
    }

    override fun stop() = record.stop()

    override fun release() {
        val error = runCatching { record.release() }.exceptionOrNull()
        CaptureAudit.released(auditId, error)
        if (error != null) throw error
    }

    /**
     * A restore hint (design §3.4): the platform re-routed or restored this record's track. Registered with the record's own looper;
     * a phone whose recorder process has none simply never calls it, and the loss detector still works from its own clock.
     */
    fun listenForRestore(onRestored: () -> Unit) {
        runCatching {
            record.addOnRoutingChangedListener(AudioRecord.OnRoutingChangedListener { onRestored() }, null)
        }.onFailure { AppLogger.w("CV:TakeoverRecord", "takeover: no routing listener (${it.javaClass.simpleName})") }
    }

    private companion object { const val TAG = "CV:TakeoverRecord" }
}

/**
 * The real platform side of a takeover (design §3.3 steps 4-7): the held record, the proof, the audio mode and the open.
 * [prove] is passed in, so the proof is its own unit.
 */
internal class AndroidTakeoverDeps(
    private val isRecordingNow: () -> Boolean,
    private val hasVoipNow: () -> Boolean,
    private val proof: (Set<Int>, () -> Boolean) -> ProofResult,
    private val audio: SystemAudioReader = SystemAudioReader(),
    private val onRestored: () -> Unit = {},
    /** Builds the composite of a K1 takeover (G02-D3 §4.1) for the stereo VOICE_CALL rate and the app's spec; null in a build that has none, which refuses a COMPOSITE source. */
    private val compositeFactory: ((CompositeSpec, Int) -> CallComposite)? = null,
    /** The recorder's audio world (G02-D3 round 4): real by default; a test fakes the mode and the VOICE_CALL record of a K1 takeover. */
    private val world: RecorderAudioWorld? = null,
) : TakeoverDeps {

    override fun isRecording() = isRecordingNow()
    override fun hasVoipSession() = hasVoipNow()
    override fun releaseHeld() = HandoffSource.releaseHeld()
    override fun releaseHeldForProof() = HandoffSource.releaseHeld(collectNow = true)
    override fun prove(sessions: Set<Int>, shouldStop: () -> Boolean): ProofResult = proof(sessions, shouldStop)

    /** Bounded 300 ms (design §3.3 step 6): a timeout, a throw or no answer is UNKNOWN, never "no call" and never "a call". */
    override fun readMode(): ModeRead {
        world?.mode?.let { return it() }
        val answer = BoundedCall.run(BoundedName.TAKEOVER_MODE, MODE_READ_MS) { audio.mode() } as? BoundedResult.Done
        return when (answer?.value) {
            AudioManager.MODE_IN_CALL -> ModeRead.IN_CALL
            AudioManager.MODE_IN_COMMUNICATION -> ModeRead.IN_COMMUNICATION
            null -> ModeRead.UNKNOWN
            else -> ModeRead.NOT_A_CALL
        }
    }

    override fun open(source: String, rate: Int, channels: Int): OpenResult {
        if (CompositeSource.isComposite(source)) return openComposite(source, rate)
        val androidSource = androidAudioSourceForKey(source) ?: return OpenResult(null, OpenFailure.OPEN_FAILED)
        val masks = if (channels >= 2) intArrayOf(AudioFormat.CHANNEL_IN_STEREO, AudioFormat.CHANNEL_IN_MONO) else intArrayOf(AudioFormat.CHANNEL_IN_MONO)
        var failure = OpenFailure.OPEN_FAILED
        for (mask in masks) {
            val ch = if (mask == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
            val min = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) continue
            val record = HostAudioRecord.open("takeover (source=$source, ch=$ch)", androidSource, rate, mask, AudioFormat.ENCODING_PCM_16BIT, min * BUFFER_FACTOR)
            if (record == null || record.state != AudioRecord.STATE_INITIALIZED) { runCatching { record?.release() }; continue }
            val audit = CaptureAudit.opened("takeover record (source=$source, ch=$ch, rate=$rate)")
            val started = runCatching { HostAudioRecord.start("takeover (source=$source, ch=$ch)", record) }
            if (started.isFailure || record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                runCatching { record.stop() }
                CaptureAudit.released(audit, runCatching { record.release() }.exceptionOrNull())
                failure = OpenFailure.START_FAILED
                continue
            }
            val wrapped = AudioRecordTakeoverRecord(record, audit)
            wrapped.listenForRestore(onRestored)
            return OpenResult(OpenedCapture(wrapped, ch, rate), null)
        }
        return OpenResult(null, failure)
    }

    /**
     * K1 (design §4.1): VOICE_CALL in STEREO (the composite needs both channels, whatever shape the file has) plus the loopback sink as the far source from the first
     * frame. The sink is opened first, so a sink that will not open costs nothing; a VOICE_CALL that will not open closes it again. Any failure is a refusal (the app takes
     * #400's loud end): never a plain VOICE_CALL continuation that would look like the composite it asked for.
     */
    private fun openComposite(source: String, rate: Int): OpenResult {
        val spec = CompositeSource.parse(source) ?: return OpenResult(null, OpenFailure.OPEN_FAILED)
        val factory = compositeFactory ?: return OpenResult(null, OpenFailure.OPEN_FAILED)
        val composite = factory(spec, rate)
        if (composite.openCandidate(spec.uids, 0L) != SwitchCode.OK) { composite.closeCandidate(); return OpenResult(null, OpenFailure.OPEN_FAILED) }
        val plain = world?.openVoiceCall?.invoke(rate) ?: open(SOURCE_VOICE_CALL, rate, 2)
        val capture = plain.capture
        if (capture == null || capture.channels != 2) {
            capture?.let { runCatching { RecordRelease.run({ it.record.stop() }, { it.record.release() }) } }
            composite.closeCandidate()
            return OpenResult(null, plain.failure ?: OpenFailure.OPEN_FAILED)
        }
        if (composite.select(FarSrc.SINK, 0L) != SwitchCode.OK) {
            RecordRelease.run({ capture.record.stop() }, { capture.record.release() })
            composite.closeCandidate()
            return OpenResult(null, OpenFailure.OPEN_FAILED)
        }
        return OpenResult(OpenedCapture(capture.record, 2, capture.rate, composite), null)
    }

    companion object {
        /** The scrcpy-style key of the voice-call source (what a plain takeover opens). */
        private const val SOURCE_VOICE_CALL = "voice-call"

        /** The mode read's bound (design §3.7-B). */
        const val MODE_READ_MS = 300L

        /** The same ring multiplier the handoff record uses (HandoffSource.BUFFER_FACTOR): a ring that never fills under a drain. */
        private const val BUFFER_FACTOR = 4
    }
}
