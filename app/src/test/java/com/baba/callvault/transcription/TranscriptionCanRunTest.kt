/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import androidx.work.NetworkType
import androidx.work.WorkInfo
import com.baba.callvault.transcription.TranscriptionCanRun.Arrival
import com.baba.callvault.transcription.TranscriptionCanRun.ModelWork
import com.baba.callvault.transcription.model.ModelDownloadFailures
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G10-F r4 (R3-M1): a speech model download counts as "arriving" (it keeps transcription work held) ONLY while it can progress:
 * RUNNING, or queued on its first attempt with no recorded failure and its network there. Retrying, a Wi-Fi-only request while the
 * phone is off Wi-Fi, and a finished (failed) one are stalled or gone, and hold nothing.
 */
class TranscriptionCanRunTest {

    private fun w(state: WorkInfo.State, attempts: Int = 0, net: NetworkType = NetworkType.UNMETERED) = ModelWork(state, attempts, net)
    private fun arrival(vararg work: ModelWork, failure: ModelDownloadFailures.Kind? = null, onUnmetered: Boolean? = true) =
        TranscriptionCanRun.arrival(work.toList(), failure, onUnmetered)

    @Test
    fun `running holds`() {
        assertEquals(Arrival.ARRIVING, arrival(w(WorkInfo.State.RUNNING, attempts = 3), failure = ModelDownloadFailures.Kind.SERVER, onUnmetered = false))
    }

    @Test
    fun `a first enqueue with its network there holds`() {
        assertEquals(Arrival.ARRIVING, arrival(w(WorkInfo.State.ENQUEUED)))
        assertEquals("any connection", Arrival.ARRIVING, arrival(w(WorkInfo.State.ENQUEUED, net = NetworkType.NOT_ROAMING), onUnmetered = false))
        assertEquals("the network cannot be read: keep, claim nothing", Arrival.ARRIVING, arrival(w(WorkInfo.State.ENQUEUED), onUnmetered = null))
    }

    @Test
    fun `retrying is blocked`() {
        assertEquals(Arrival.RETRYING, arrival(w(WorkInfo.State.ENQUEUED, attempts = 2)))
        assertEquals("a recorded failure on a fresh request", Arrival.RETRYING, arrival(w(WorkInfo.State.ENQUEUED), failure = ModelDownloadFailures.Kind.NETWORK))
        assertEquals(Arrival.RETRYING, arrival(w(WorkInfo.State.BLOCKED, attempts = 2, net = NetworkType.NOT_ROAMING)))
    }

    @Test
    fun `one stopped attempt with no recorded cause is still arriving, two are a retry`() {
        assertEquals(Arrival.ARRIVING, arrival(w(WorkInfo.State.ENQUEUED, attempts = 1)))
        assertEquals("a cause was recorded", Arrival.RETRYING, arrival(w(WorkInfo.State.ENQUEUED, attempts = 1), failure = ModelDownloadFailures.Kind.NETWORK))
        assertEquals(Arrival.RETRYING, arrival(w(WorkInfo.State.ENQUEUED, attempts = 2)))
    }

    @Test
    fun `a Wi-Fi-only request that is not running while off Wi-Fi is blocked`() {
        assertEquals(Arrival.WAITING_FOR_WIFI, arrival(w(WorkInfo.State.ENQUEUED), onUnmetered = false))
    }

    @Test
    fun `failed, cancelled or no work is none`() {
        assertEquals(Arrival.NONE, arrival(w(WorkInfo.State.FAILED, attempts = 4)))
        assertEquals(Arrival.NONE, arrival(w(WorkInfo.State.CANCELLED)))
        assertEquals(Arrival.NONE, arrival())
    }

    @Test
    fun `an import running beside a stalled download holds`() {
        assertEquals(Arrival.ARRIVING, arrival(w(WorkInfo.State.ENQUEUED, attempts = 2), w(WorkInfo.State.RUNNING)))
    }
}
