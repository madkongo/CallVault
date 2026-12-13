package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #576 M3 and L4. A worker that goes foreground is stopped by WorkManager in three ways the app can influence: a cancel it issues
 * (the stop is queued on WorkManager's executor, so a promotion that joins in the gap queues its START behind the STOP), a REPLACE or
 * CANCEL_AND_REENQUEUE enqueue (the same), and a WorkManager constraint that is lost mid-run. And on API 30 WorkManager promotes
 * EXPEDITED work itself, bypassing the helper. This guard keeps the three closed:
 * - every cancel and every REPLACE / CANCEL_AND_REENQUEUE enqueue goes through [com.baba.callvault.utils.PromotedWork], except in the listed
 *   files, which only ever touch work that never goes foreground (the reason is the value);
 * - no worker uses `setExpedited`;
 * - a request of a promoting worker carries WorkManager constraints only in the listed files, each with the reason they stay.
 */
class PromotedWorkGuardTest {

    private companion object {
        const val HELPER = "utils/PromotedWork.kt"

        // Exact calls only. A second call, even in a plain worker, needs review. The two controls invoke
        // local callbacks whose production implementations delegate to PromotedWork.
        val RAW_CANCEL_ALLOWED = mapOf(
            "data/waveform/WaveformDrawWorker.kt" to listOf("cancelUniqueWork(pageWorkName(displayName))"),
            "services/recording/KeepAliveRetry.kt" to listOf("cancelUniqueWork(WORK_NAME)"),
            "services/recording/aftercall/AfterCallWork.kt" to listOf("cancelUniqueWork(uniqueName)"),
            "system/storage/StorageRouter.kt" to listOf("cancelUniqueWork(copyWorkName(displayName))"),
            "system/storage/DriveCopyRequeue.kt" to listOf("cancelWorkById(it)"),
            "system/storage/WaitingRecordingsWorker.kt" to listOf("cancelUniqueWork(PERIODIC_NAME)"),
            "system/updates/UpdateScheduler.kt" to listOf("cancelUniqueWork(WORK_NAME)"),
            "transcription/model/ModelDownloadWorker.kt" to listOf("cancelUniqueWork(workNameFor(model))"),
            "summary/SummaryControl.kt" to listOf("cancelUniqueWork(context, RUN_WORK_PREFIX + name)"),
            "transcription/TranscriptionControl.kt" to listOf(
                "cancelUniqueWork(context, TAP_WORK_PREFIX + name)",
                "cancelUniqueWork(context, TranscriptionScheduler.AFTER_CALL_WORK_PREFIX + name)",
                "cancelUniqueWork(context, TranscriptionScheduler.PARKED_WORK_PREFIX + key)",
            ),
        )

        /** Files with a REPLACE / CANCEL_AND_REENQUEUE enqueue (or a periodic enqueue) of work that never goes foreground. */
        val RAW_REPLACE_ALLOWED = mapOf(
            "data/recordings/CatalogSeedWorker.kt" to "catalog seed, a plain worker",
            "data/recordings/DrivePresenceWorker.kt" to "Drive presence, a plain worker",
            "services/recording/KeepAliveRetry.kt" to "the keep-alive retry, a plain worker",
            "services/recording/aftercall/AfterCallWork.kt" to "the after-call copy work, a plain worker",
            "data/trash/TrashEmptyWorker.kt" to "empties the trash, a plain worker",
            "system/interop/TextSidecarRefreshWorker.kt" to "sidecar refresh, a plain worker",
            "system/settings/TransferSnapshot.kt" to "settings snapshot, a plain worker",
            "system/storage/CutOffRescueWorker.kt" to "the cut-off rescue, a plain worker",
            "system/storage/WaitingRecordingsWorker.kt" to "its own periodic check, a plain worker",
            "system/updates/UpdateReadyNotice.kt" to "a notice, a plain worker",
            "system/updates/UpdateScheduler.kt" to "the update check and install: not foreground yet; BabApps #563",
        )

        /** Files whose requests of a promoting worker keep WorkManager constraints, and why the constraint must stay on the request. */
        val CONSTRAINTS_KEPT = mapOf(
            // BabApps #597 commit 7a: the builders moved out of TranscriptionScheduler.kt unchanged; #597 commit 7b empties this entry.
            "transcription/TranscriptionRequests.kt" to
                "charger, network, battery and storage decide WHEN a run may start (a user setting); in the worker they would be a retry on a back-off of up to 5 h, " +
                "or a poll, instead of WorkManager's own wake the moment the condition holds",
            "system/storage/DriveCatchUpWorker.kt" to "the Drive network rule decides when a catch-up may start; a lost network is a real stop of the run",
            "system/storage/SyncScheduler.kt" to "the Drive network rule decides when the sweep may start; a lost network is a real stop of the run",
        )

        val RAW_CANCEL = Regex("""(?<!\bPromotedWork\.)\b(?:cancelUniqueWork|cancelWorkById|cancelAllWorkByTag|cancelAllWork|pruneWork|createCancelPendingIntent)\b""")
        val ENQUEUE = Regex("""\.(enqueueUniqueWork|enqueueUniquePeriodicWork)\(""")
        val EXPEDITED = Regex("""\bsetExpedited\(""")
        val PROMOTING_CLASS = Regex("""class\s+(\w+)\s*\([^)]*\)\s*:\s*\w*Worker\b""")

        /** Findings of one source: the raw cancels, the raw REPLACE enqueues, and the raw periodic enqueues. */
        fun rawCancels(masked: String): List<Int> = RAW_CANCEL.findAll(masked)
            .filter { m ->
                val end = m.range.last + 1
                masked.substring(end).trimStart().startsWith("(") ||
                    masked.substring(0, m.range.first).trimEnd().endsWith("::")
            }.map { it.range.first }.toList()

        fun rawReplaces(masked: String): List<Int> = ENQUEUE.findAll(masked).mapNotNull { m ->
            val open = m.range.last
            val close = GuardKit.matching(masked, open)
            val args = masked.substring(open, close)
            m.range.first.takeIf { m.groupValues[1] == "enqueueUniquePeriodicWork" || "REPLACE" in args.replace("APPEND_OR_REPLACE", "") }
        }.toList()

        /** Names of the worker classes in [sources] that go foreground (they own a ForegroundPromotion). */
        fun promotingWorkers(sources: List<Pair<String, String>>): Set<String> = sources
            .filter { (_, src) -> "ForegroundPromotion(" in GuardKit.clean(src).masked }
            .flatMap { (_, src) -> PROMOTING_CLASS.findAll(GuardKit.clean(src).masked).map { it.groupValues[1] }.toList() }
            .toSet()

        /** Whether [masked] builds a request of one of [workers] and sets WorkManager constraints on it (or builds them for it). */
        fun constrainsPromoting(masked: String, workers: Set<String>): Boolean =
            workers.any { Regex("""RequestBuilder<$it>""").containsMatchIn(masked) } &&
                Regex("""\.setConstraints\(|Constraints\.Builder\(""").containsMatchIn(masked)
    }

    @Test
    fun everyCancelOfPossiblyForegroundWorkGoesThroughThePromotedWorkHelper() {
        val sources = GuardKit.mainSources().toMap()
        val found = sources.filterKeys { it != HELPER }.mapValues { (_, src) ->
            val masked = GuardKit.clean(src).masked
            rawCancels(masked).map { offset ->
                val open = masked.indexOf('(', offset)
                if (open < 0 || masked.substring(0, offset).trimEnd().endsWith("::")) masked.substring(offset).take(60)
                else masked.substring(offset, GuardKit.matching(masked, open) + 1)
            }
        }.filterValues { it.isNotEmpty() }
        assertEquals("Cancel promoted work through PromotedWork", RAW_CANCEL_ALLOWED, found)
        val helper = GuardKit.clean(sources.getValue(HELPER)).masked
        val calls = rawCancels(helper).filterNot { helper.take(it).endsWith("fun ") }
        assertEquals(3, calls.size)
        for (offset in calls) {
            assertTrue(helper.take(offset).trimEnd().endsWith("ForegroundRegistry.marking { workManager."))
        }
    }

    @Test
    fun everyReplacingEnqueueGoesThroughThePromotedWorkHelper() {
        val found = GuardKit.mainSources()
            .filter { (path, _) -> path != HELPER && path !in RAW_REPLACE_ALLOWED }
            .flatMap { (path, src) -> GuardKit.clean(src).let { c -> rawReplaces(c.masked).map { "$path:${c.lineOf(it)}" } } }
        assertEquals("BabApps #576 M3: REPLACE / CANCEL_AND_REENQUEUE through PromotedWork.enqueueUnique / enqueueUniquePeriodic", emptyList<String>(), found)
    }

    @Test
    fun theAllowedFilesStayTrueToTheirReason() {
        val sources = GuardKit.mainSources().toMap()
        val promoting = sources.filter { "ForegroundPromotion(" in GuardKit.clean(it.value).masked }.keys
        val both = (RAW_CANCEL_ALLOWED.keys + RAW_REPLACE_ALLOWED.keys).filter { it in promoting }
        val gone = (RAW_CANCEL_ALLOWED.keys + RAW_REPLACE_ALLOWED.keys + CONSTRAINTS_KEPT.keys).filter { it !in sources }
        assertEquals("a listed file is itself a promoting worker", emptyList<String>(), both)
        assertEquals("a listed file no longer exists; update the guard with the change", emptyList<String>(), gone)
    }

    @Test
    fun noWorkerIsExpedited() {
        val found = GuardKit.mainSources().filter { (_, src) -> EXPEDITED.containsMatchIn(GuardKit.clean(src).masked) }.map { it.first }
        assertEquals("BabApps #576 L4: setExpedited makes WorkManager (API 30) go foreground itself, past ForegroundPromotion", emptyList<String>(), found)
    }

    @Test
    fun promotingWorkersCarryConstraintsOnlyWhereTheyAreListed() {
        val sources = GuardKit.mainSources()
        val workers = promotingWorkers(sources)
        assertTrue("the scan found fewer promoting workers than expected: $workers", workers.size >= 6)
        val found = sources
            .filter { (path, src) -> path !in CONSTRAINTS_KEPT && constrainsPromoting(GuardKit.clean(src).masked, workers) }
            .map { it.first }
        assertEquals("a request of a promoting worker has a WorkManager constraint: list it, with the reason, or move it into the worker", emptyList<String>(), found)
    }

    // ---- the scans trip on a sample

    @Test
    fun aRawCancelTrips() {
        assertEquals(1, rawCancels(GuardKit.clean("fun f(w: WorkManager) { w.cancelUniqueWork(\"x\") }").masked).size)
        assertEquals(0, rawCancels(GuardKit.clean("fun f(w: WorkManager) { PromotedWork.cancelUniqueWork(w, \"x\") }").masked).size)
    }

    @Test
    fun aRawReplaceOrPeriodicEnqueueTrips() {
        assertEquals(1, rawReplaces(GuardKit.clean("fun f(w: WorkManager) { w.enqueueUniqueWork(n, ExistingWorkPolicy.REPLACE, r) }").masked).size)
        assertEquals(0, rawReplaces(GuardKit.clean("fun f(w: WorkManager) { w.enqueueUniqueWork(n, ExistingWorkPolicy.APPEND_OR_REPLACE, r) }").masked).size)
        assertEquals(1, rawReplaces(GuardKit.clean("fun f(w: WorkManager) { w.enqueueUniquePeriodicWork(n, p, r) }").masked).size)
    }

    @Test
    fun aConstraintOnAPromotingWorkerTrips() {
        val src = "class W(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) { val x = ForegroundPromotion(this) }\n" +
            "fun f() = OneTimeWorkRequestBuilder<W>().setConstraints(Constraints.Builder().setRequiresCharging(true).build()).build()"
        val workers = promotingWorkers(listOf("W.kt" to src))
        assertEquals(setOf("W"), workers)
        assertTrue(constrainsPromoting(GuardKit.clean(src).masked, workers))
        assertTrue(!constrainsPromoting(GuardKit.clean("fun f() = OneTimeWorkRequestBuilder<W>().build()").masked, workers))
    }

    @Test
    fun anExpeditedWorkerTrips() {
        assertTrue(EXPEDITED.containsMatchIn(GuardKit.clean("OneTimeWorkRequestBuilder<W>().setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)").masked))
    }

    /** BabApps #576 M1: the delayed gate kick may itself be RUNNING when it asks for its successor, and KEEP would drop that one. */
    @Test
    fun theDelayedGateKickIsNeverEnqueuedWithKeep() {
        val kick = GuardKit.mainSources().single { it.first.endsWith("transcription/TranscriptionKick.kt") }.second
        val code = GuardKit.clean(kick).code
        val calls = Regex("""enqueueUniqueWork\(\s*JOB_NAME_DELAYED\s*,\s*([\w.]+)""").findAll(code).map { it.groupValues[1] }.toList()
        assertTrue("no enqueue of the delayed kick found", calls.isNotEmpty())
        assertTrue("the delayed kick is enqueued with $calls: a running one would drop its successor", calls.all { it.endsWith("APPEND_OR_REPLACE") })
    }

    @Test
    fun everyCancelAndPruneFormTrips() {
        for (method in listOf("cancelUniqueWork", "cancelWorkById", "cancelAllWorkByTag", "cancelAllWork", "pruneWork")) {
            for (raw in listOf("wm.$method()", "wm?. $method ()", "with(wm) { $method() }", "wm::$method")) {
                assertEquals(raw, 1, rawCancels(GuardKit.clean(raw).masked).size)
            }
            assertTrue(rawCancels("PromotedWork.$method(wm)").isEmpty())
        }
    }
}
