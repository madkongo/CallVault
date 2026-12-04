/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.media.AudioRecord
import android.media.AudioTimestamp

/** The loopback sink of [VoipAudioPolicy] as a [SinkSource]; its release writes the outcome to the capture ledger, as every record here does. */
internal class AndroidSinkSource private constructor(private val record: AudioRecord, private val auditId: Int) : SinkSource {
    override val sampleRate: Int get() = record.sampleRate
    override val channels: Int get() = record.channelCount.coerceAtLeast(1)

    override fun read(buf: ShortArray, off: Int, len: Int): Int = record.read(buf, off, len)

    override fun readNow(buf: ShortArray, off: Int, len: Int): Int = record.read(buf, off, len, AudioRecord.READ_NON_BLOCKING)

    override fun timestamp(): Pair<Long, Long>? {
        val ts = AudioTimestamp()
        val status = runCatching { record.getTimestamp(ts, AudioTimestamp.TIMEBASE_BOOTTIME) }.getOrDefault(AudioRecord.ERROR)
        return if (status == AudioRecord.SUCCESS) ts.nanoTime to ts.framePosition else null
    }

    override fun stop() { runCatching { record.stop() } }

    override fun release() {
        val error = runCatching { record.release() }.exceptionOrNull()
        CaptureAudit.released(auditId, error)
    }

    companion object {
        /** Opens and starts the sink; null when the policy is not armed, the sink does not initialise, or it will not start. Whatever failed is released. */
        fun open(): SinkSource? {
            val record = VoipAudioPolicy.createSink() ?: return null
            val audit = CaptureAudit.opened("carrier far sink (policy submix)")
            val started = runCatching { HostAudioRecord.start("carrier far sink", record) }
            if (started.isFailure || record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                runCatching { record.stop() }
                CaptureAudit.released(audit, runCatching { record.release() }.exceptionOrNull())
                return null
            }
            return AndroidSinkSource(record, audit)
        }
    }
}
