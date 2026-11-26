package com.baba.callvault.utils

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.transcription.model.ModelTransferWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * H1 (BabApps #444): WorkManager sets the stop reason on every API level. On Android 11 (SDK 30) a cancel must still read as
 * "cancelled by the app", so ModelTransferWorker deletes its partial backup document instead of leaving it for a re-run
 * that will never come.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class WorkerStopReasonTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun aCancelOnSdk30ReadsAsCancelledByTheApp() {
        val worker = TestListenableWorkerBuilder<ModelTransferWorker>(context).build()

        worker.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP)

        assertEquals(WorkInfo.STOP_REASON_CANCELLED_BY_APP, worker.workerStopReason())
    }

    @Test
    fun aCancelIsNeverReRunSoItsPartialDocumentIsDeleted() {
        val worker = TestListenableWorkerBuilder<ModelTransferWorker>(context).build()
        worker.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP)

        assertFalse(ModelTransferWorker.willRunAgain(worker.isStopped, worker.workerStopReason()))
    }

    @Test
    fun aSystemStopIsReRunSoItsPartialDocumentIsKept() {
        val worker = TestListenableWorkerBuilder<ModelTransferWorker>(context).build()
        worker.stop(WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY)

        assertTrue(ModelTransferWorker.willRunAgain(worker.isStopped, worker.workerStopReason()))
    }

    @Test
    fun aRunThatWasNotStoppedIsNotReRun() {
        assertFalse(ModelTransferWorker.willRunAgain(isStopped = false, stopReason = WorkInfo.STOP_REASON_CANCELLED_BY_APP))
    }
}
