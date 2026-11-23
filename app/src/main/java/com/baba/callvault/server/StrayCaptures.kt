/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/** One capture the recorder created, as the registry sees it. Wraps an AudioRecord in production. */
internal interface CaptureHandle {
    val label: String
    val sessionId: Int
    fun isReleased(): Boolean
    fun isStarted(): Boolean
    fun stop()
    fun release()
}

/** What [StrayCaptureRegistry.releaseAll] did to one capture. */
internal data class ReleasedCapture(val label: String, val sessionId: Int, val wasStarted: Boolean, val error: String?)

/**
 * Strong references to every capture the recorder creates, so a capture that leaked (started, never released) can be
 * stopped and released in place when the microphone indicator stays on after a call (GitHub #92).
 *
 * Captures that were released by their owners drop out on the next [register] or query, so nothing piles up.
 *
 * The references are strong ON PURPOSE: a started record whose owner dropped it must stay stoppable. A weak reference
 * would let the finalizer release it without stop(), which is the shape of the microphone-op leak itself.
 */
internal class StrayCaptureRegistry {
    private val handles = ArrayList<CaptureHandle>()

    @Synchronized
    fun register(handle: CaptureHandle) {
        handles.removeAll { it.isReleased() }
        handles.add(handle)
    }

    /** Session ids of the captures that have not been released. */
    @Synchronized
    fun liveSessionIds(): Set<Int> {
        handles.removeAll { it.isReleased() }
        return handles.map { it.sessionId }.toSet()
    }

    /**
     * Stops, then releases, every capture not yet released; one that fails does not stop the others, and its failure
     * is reported. Returns what it did, in registration order.
     */
    @Synchronized
    fun releaseAll(): List<ReleasedCapture> = release(snapshot())

    /** The captures not yet released, as they are now: what a release decided on at one moment may touch. */
    @Synchronized
    fun snapshot(): List<CaptureHandle> {
        handles.removeAll { it.isReleased() }
        return handles.toList()
    }

    /** Stops, then releases, exactly [chosen]; a capture registered after the snapshot is not touched. */
    @Synchronized
    fun release(chosen: List<CaptureHandle>): List<ReleasedCapture> {
        val out = chosen.filter { !it.isReleased() }.map { h ->
            val wasStarted = runCatching { h.isStarted() }.getOrDefault(false)
            val stopError = runCatching { h.stop() }.exceptionOrNull()
            val releaseError = runCatching { h.release() }.exceptionOrNull()
            val error = (stopError ?: releaseError)?.let { it.javaClass.simpleName + ": " + it.message }
            ReleasedCapture(h.label, h.sessionId, wasStarted, error)
        }
        handles.removeAll { it.isReleased() }
        return out
    }

    @Synchronized
    fun sizeForTest(): Int {
        handles.removeAll { it.isReleased() }
        return handles.size
    }

    companion object {
        /** The one registry of this recorder process. */
        val shared = StrayCaptureRegistry()
    }
}

/** An [android.media.AudioRecord] as a registry entry. */
internal class AudioRecordHandle(override val label: String, private val record: android.media.AudioRecord) : CaptureHandle {
    override val sessionId: Int = runCatching { record.audioSessionId }.getOrDefault(-1)
    override fun isReleased() = runCatching { record.state == android.media.AudioRecord.STATE_UNINITIALIZED }.getOrDefault(true)
    override fun isStarted() = runCatching { record.recordingState == android.media.AudioRecord.RECORDSTATE_RECORDING }.getOrDefault(false)
    override fun stop() = record.stop()
    override fun release() = record.release()

    companion object {
        /** Registers [record] (when not null) in the shared registry and returns it unchanged. */
        fun track(label: String, record: android.media.AudioRecord?): android.media.AudioRecord? {
            if (record != null) StrayCaptureRegistry.shared.register(AudioRecordHandle(label, record))
            return record
        }
    }
}
