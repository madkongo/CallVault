/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import androidx.work.NetworkType
import androidx.work.WorkInfo
import com.baba.callvault.transcription.model.ModelDownloadFailures
import com.baba.callvault.ui.screens.waitingLabelOf
import com.baba.callvault.transcription.model.ModelDownloadWorker
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the download row shows, for every combination that can actually occur.
 *
 * The interesting cases are the contradictions: WorkManager keeps terminal work around for its own
 * bookkeeping, so "the last download failed" and "the model is on the device" are both true after a
 * failed attempt followed by a successful one.
 */
class ModelDownloadStateTest {

    @Test
    fun `an installed model is installed whatever the work says`() {
        // A finished download leaves SUCCEEDED behind; a previously failed one leaves FAILED. Neither
        // may contradict a file that is verifiably on disk.
        listOf(null, WorkInfo.State.SUCCEEDED, WorkInfo.State.FAILED, WorkInfo.State.RUNNING).forEach {
            assertEquals(
                "work state $it",
                ModelDownloadState.Installed,
                ModelDownloadState.from(isInstalled = true, workState = it, percent = 40, error = null)
            )
        }
    }

    @Test
    fun `no work and no file is simply absent`() {
        assertEquals(
            ModelDownloadState.Absent,
            ModelDownloadState.from(isInstalled = false, workState = null, percent = null, error = null)
        )
    }

    @Test
    fun `a running download reports its percentage`() {
        assertEquals(
            ModelDownloadState.Downloading(37),
            ModelDownloadState.from(isInstalled = false, workState = WorkInfo.State.RUNNING, percent = 37, error = null)
        )
    }

    @Test
    fun `running with no figure yet is waiting, not zero percent`() {
        // 0% and "waiting for Wi-Fi" look identical on a bar and mean very different things to
        // somebody wondering why nothing is happening.
        assertEquals(
            ModelDownloadState.Waiting(ModelDownloadState.WaitWhy.PENDING),
            ModelDownloadState.from(isInstalled = false, workState = WorkInfo.State.RUNNING, percent = null, error = null)
        )
    }

    @Test
    fun `queued work is waiting`() {
        // Covers the moment after a tap, and a retry sitting on its backoff after an interruption —
        // which is the shape a 3.46 GB download spends a good deal of its life in.
        listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED).forEach {
            assertEquals(
                "work state $it",
                // G10 §7.4: with no network known, nothing is claimed about Wi-Fi.
                ModelDownloadState.Waiting(ModelDownloadState.WaitWhy.PENDING),
                ModelDownloadState.from(isInstalled = false, workState = it, percent = null, error = null)
            )
        }
    }

    @Test
    fun `a failure carries its reason so the row can explain itself`() {
        assertEquals(
            ModelDownloadState.Failed(ModelDownloadWorker.ERROR_NO_SPACE),
            ModelDownloadState.from(
                isInstalled = false,
                workState = WorkInfo.State.FAILED,
                percent = null,
                error = ModelDownloadWorker.ERROR_NO_SPACE
            )
        )
    }

    @Test
    fun `a cancelled download leaves the model absent rather than failed`() {
        // The user stopped it. Telling them it failed would be blaming the app for their decision.
        assertEquals(
            ModelDownloadState.Absent,
            ModelDownloadState.from(isInstalled = false, workState = WorkInfo.State.CANCELLED, percent = 60, error = null)
        )
    }

    @Test
    fun `succeeded but no file means the model was deleted afterwards`() {
        assertEquals(
            ModelDownloadState.Absent,
            ModelDownloadState.from(isInstalled = false, workState = WorkInfo.State.SUCCEEDED, percent = 100, error = null)
        )
    }

    @Test
    fun `a cancelled download with bytes on disk is paused, not absent`() {
        // Measured on the emulator: cancelling at 976 MB keeps the file, and restarting resumes
        // from exactly that offset. Showing "Download, 3.5 GB" would hide a gigabyte the user has
        // already paid for and make it look as though they must start again.
        assertEquals(
            ModelDownloadState.Paused(976_902_511L),
            ModelDownloadState.from(
                isInstalled = false,
                workState = WorkInfo.State.CANCELLED,
                percent = 28,
                error = null,
                partialBytes = 976_902_511L
            )
        )
    }

    @Test
    fun `a partial download survives the app being restarted`() {
        // No work info at all: a new process, days later. The bytes are still on disk and still
        // resumable, so the row must still offer to continue rather than to begin.
        assertEquals(
            ModelDownloadState.Paused(168_932_169L),
            ModelDownloadState.from(
                isInstalled = false,
                workState = null,
                percent = null,
                error = null,
                partialBytes = 168_932_169L
            )
        )
    }

    @Test
    fun `bytes on disk do not turn a running download into a paused one`() {
        // The partial file exists throughout a download, so this ordering matters: a live download
        // must keep reporting its percentage rather than flipping to "resume".
        assertEquals(
            ModelDownloadState.Downloading(28),
            ModelDownloadState.from(
                isInstalled = false,
                workState = WorkInfo.State.RUNNING,
                percent = 28,
                error = null,
                partialBytes = 976_902_511L
            )
        )
    }

    @Test
    fun `an installed model is never paused, whatever is left on disk`() {
        assertEquals(
            ModelDownloadState.Installed,
            ModelDownloadState.from(
                isInstalled = true,
                workState = null,
                percent = null,
                error = null,
                partialBytes = 976_902_511L
            )
        )
    }

    @Test
    fun `a running import reports its percentage`() {
        assertEquals(
            ModelDownloadState.Importing(40),
            ModelDownloadState.from(
                isInstalled = false, workState = null, percent = null, error = null,
                importState = WorkInfo.State.RUNNING, importPercent = 40
            )
        )
    }

    @Test
    fun `a queued import is importing with no figure`() {
        assertEquals(
            ModelDownloadState.Importing(null),
            ModelDownloadState.from(
                isInstalled = false, workState = null, percent = null, error = null,
                importState = WorkInfo.State.ENQUEUED
            )
        )
    }

    @Test
    fun `a failed import names the other model`() {
        assertEquals(
            ModelDownloadState.ImportFailed("other-model", "small"),
            ModelDownloadState.from(
                isInstalled = false, workState = null, percent = null, error = null,
                importState = WorkInfo.State.FAILED,
                importError = "other-model", importOtherModelId = "small"
            )
        )
    }

    @Test
    fun `a running download hides an earlier import failure`() {
        assertEquals(
            ModelDownloadState.Downloading(10),
            ModelDownloadState.from(
                isInstalled = false, workState = WorkInfo.State.RUNNING, percent = 10, error = null,
                importState = WorkInfo.State.FAILED, importError = "wrong-file"
            )
        )
    }

    @Test
    fun `an installed model ignores a failed import`() {
        assertEquals(
            ModelDownloadState.Installed,
            ModelDownloadState.from(
                isInstalled = true, workState = null, percent = null, error = null,
                importState = WorkInfo.State.FAILED, importError = "wrong-file"
            )
        )
    }

    @Test
    fun `a failed import wins over a failed download`() {
        assertEquals(
            ModelDownloadState.ImportFailed("unreadable", null),
            ModelDownloadState.from(
                isInstalled = false, workState = WorkInfo.State.FAILED, percent = null, error = "x",
                importState = WorkInfo.State.FAILED, importError = "unreadable"
            )
        )
    }

    @Test
    fun `a failed import keeps the paused bytes`() {
        assertEquals(
            ModelDownloadState.ImportFailed("wrong-file", null, partialBytes = 7L),
            ModelDownloadState.from(
                isInstalled = false, workState = WorkInfo.State.CANCELLED, percent = null, error = null,
                partialBytes = 7L, importState = WorkInfo.State.FAILED, importError = "wrong-file"
            )
        )
    }

    @Test
    fun `paused bytes still show when no work is running`() {
        assertEquals(
            ModelDownloadState.Paused(5L),
            ModelDownloadState.from(
                isInstalled = false, workState = null, percent = null, error = null,
                partialBytes = 5L, importState = null
            )
        )
    }

    @Test
    fun `a download failure newer than an import failure is shown`() {
        assertEquals(
            ModelDownloadState.Failed("verification-failed"),
            ModelDownloadState.from(
                isInstalled = false, workState = WorkInfo.State.FAILED, percent = null,
                error = "verification-failed", downloadFailedAt = 2_000L,
                importState = WorkInfo.State.FAILED, importError = "wrong-file", importFailedAt = 1_000L
            )
        )
    }

    @Test
    fun `an import failure newer than a download failure is shown`() {
        assertEquals(
            ModelDownloadState.ImportFailed("wrong-file", null),
            ModelDownloadState.from(
                isInstalled = false, workState = WorkInfo.State.FAILED, percent = null,
                error = "verification-failed", downloadFailedAt = 1_000L,
                importState = WorkInfo.State.FAILED, importError = "wrong-file", importFailedAt = 2_000L
            )
        )
    }

    @Test
    fun `a failure without a time counts as the older one`() {
        assertEquals(
            ModelDownloadState.Failed("verification-failed"),
            ModelDownloadState.from(
                isInstalled = false, workState = WorkInfo.State.FAILED, percent = null,
                error = "verification-failed", downloadFailedAt = 1_000L,
                importState = WorkInfo.State.FAILED, importError = "wrong-file", importFailedAt = null
            )
        )
    }

    // ---- G10 §7.4 (#310): the waiting row tells the truth (G10 §11 Small (F) `ModelDownloadStateTest`) ----

    private fun waiting(state: WorkInfo.State, attempts: Int, failure: ModelDownloadFailures.Kind?, network: NetworkType?) =
        ModelDownloadState.from(
            isInstalled = false, workState = state, percent = null, error = null,
            attempts = attempts, lastFailure = failure, network = network,
        )

    @Test
    fun `the five rows of the wording table, for ENQUEUED and BLOCKED`() {
        listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED).forEach { s ->
            assertEquals("$s 0 attempts UNMETERED", ModelDownloadState.Waiting(ModelDownloadState.WaitWhy.WIFI), waiting(s, 0, null, NetworkType.UNMETERED))
            assertEquals("$s 0 attempts NOT_ROAMING", ModelDownloadState.Waiting(ModelDownloadState.WaitWhy.CONNECTION), waiting(s, 0, null, NetworkType.NOT_ROAMING))
            assertEquals("$s 0 attempts CONNECTED", ModelDownloadState.Waiting(ModelDownloadState.WaitWhy.CONNECTION), waiting(s, 0, null, NetworkType.CONNECTED))
            NetworkType.entries.forEach { net ->
                assertEquals("$s retry SERVER $net", ModelDownloadState.Waiting(ModelDownloadState.WaitWhy.SERVER_ERROR), waiting(s, 2, ModelDownloadFailures.Kind.SERVER, net))
                assertEquals("$s retry NETWORK $net", ModelDownloadState.Waiting(ModelDownloadState.WaitWhy.CONNECTION_LOST), waiting(s, 1, ModelDownloadFailures.Kind.NETWORK, net))
                assertEquals("$s retry absent $net", ModelDownloadState.Waiting(ModelDownloadState.WaitWhy.PENDING), waiting(s, 1, null, net))
            }
        }
    }

    @Test
    fun `a first attempt's stale failure is not shown, and a retry never claims Wi-Fi`() {
        // A kind left from an earlier enqueue: with 0 attempts this request has not failed yet.
        assertEquals(ModelDownloadState.Waiting(ModelDownloadState.WaitWhy.WIFI), waiting(WorkInfo.State.ENQUEUED, 0, ModelDownloadFailures.Kind.SERVER, NetworkType.UNMETERED))
        // SPACE is not a retry cause the table names: "Waiting to download".
        assertEquals(ModelDownloadState.Waiting(ModelDownloadState.WaitWhy.PENDING), waiting(WorkInfo.State.ENQUEUED, 3, ModelDownloadFailures.Kind.SPACE, NetworkType.UNMETERED))
    }

    @Test
    fun `a retry with no recorded cause says Wi-Fi only when Wi-Fi really is missing (G10-F r2 G-L2)`() {
        fun retry(onUnmetered: Boolean?, net: NetworkType = NetworkType.UNMETERED) = ModelDownloadState.from(
            isInstalled = false, workState = WorkInfo.State.ENQUEUED, percent = null, error = null,
            attempts = 2, lastFailure = null, network = net, onUnmeteredNow = onUnmetered,
        )
        assertEquals(ModelDownloadState.Waiting(ModelDownloadState.WaitWhy.WIFI), retry(onUnmetered = false))
        assertEquals("on Wi-Fi it is not waiting for Wi-Fi", ModelDownloadState.Waiting(ModelDownloadState.WaitWhy.PENDING), retry(onUnmetered = true))
        assertEquals("unknown network", ModelDownloadState.Waiting(ModelDownloadState.WaitWhy.PENDING), retry(onUnmetered = null))
        assertEquals("not a Wi-Fi-only request", ModelDownloadState.Waiting(ModelDownloadState.WaitWhy.PENDING), retry(onUnmetered = false, net = NetworkType.NOT_ROAMING))
    }

    @Test
    fun `the summariser's row says Wi-Fi only for the Wi-Fi reason (G10-F r2 G-L3)`() {
        assertEquals(com.baba.callvault.R.string.summary_model_waiting, com.baba.callvault.ui.screens.summaryWaitingLabelOf(ModelDownloadState.WaitWhy.WIFI))
        ModelDownloadState.WaitWhy.entries.filter { it != ModelDownloadState.WaitWhy.WIFI }.forEach {
            assertEquals("$it", waitingLabelOf(it), com.baba.callvault.ui.screens.summaryWaitingLabelOf(it))
        }
        val summary = com.baba.callvault.testing.SourceBlock.file("ui/screens/SummarySection.kt")
        assertTrue(summary.contains("summaryWaitingLabelOf(current.why)"))
    }

    @Test
    fun `every waiting reason has its own words, and Wi-Fi keeps the old string`() {
        val labels = ModelDownloadState.WaitWhy.entries.associateWith { waitingLabelOf(it) }
        assertEquals(com.baba.callvault.R.string.transcription_model_waiting, labels.getValue(ModelDownloadState.WaitWhy.WIFI))
        assertEquals("two reasons share words: $labels", labels.size, labels.values.toSet().size)
    }

    // Row 125 (BabApps #528): the Wi-Fi note follows a network event while the screen is shown, not only a resume.
    @Test
    fun `a network event re-reads the state without any work change or resume`() = runTest {
        val work = MutableStateFlow("enqueued")
        val ticks = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        var onUnmetered = true
        val seen = mutableListOf<Pair<String, Boolean>>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            withNetworkTicks(work, ticks).collect { seen += it to onUnmetered }
        }
        assertEquals(listOf("enqueued" to true), seen)

        onUnmetered = false // the Wi-Fi dropped
        ticks.emit(Unit)
        assertEquals(listOf("enqueued" to true, "enqueued" to false), seen)
        job.cancel()
    }

    @Test
    fun `without network events the state is read once per work change as before`() = runTest {
        val work = MutableStateFlow("a")
        val seen = mutableListOf<String>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            withNetworkTicks(work, emptyFlow()).collect { seen += it }
        }
        work.value = "b"
        assertEquals(listOf("a", "b"), seen)
        job.cancel()
    }

    @Test
    fun `a signal-strength change that repeats the same unmetered answer is not a tick`() = runTest {
        val states = kotlinx.coroutines.flow.flowOf(true, true, true, false, false, true)
        val ticks = mutableListOf<Unit>()
        unmeteredTicks(states).collect { ticks += it }
        assertEquals(3, ticks.size)
    }
}
