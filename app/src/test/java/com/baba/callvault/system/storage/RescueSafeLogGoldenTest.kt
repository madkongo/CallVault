/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.repair.RepairOutcome
import com.baba.callvault.system.storage.repair.RepairScan
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.LogSalt
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.Vocabulary
import com.baba.callvault.utils.safelog.templates.RepairLines
import com.baba.callvault.utils.safelog.templates.RescueLines
import com.baba.callvault.guards.GuardKit
import com.baba.callvault.data.recordings.db.RepairScanStateEntry
import java.io.File
import java.io.IOException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #484, batch S2 (design W3-G12B2 §10, §8 "same values, same bytes"): the rescue, repair, publish and retention lines as
 * typed templates.
 * - **Goldens:** every moved line renders the text it had as a String, written out literally here (the retention line the
 *   g01 script greps, `retention: sweep ran (deletedLocal=…`, included). The two lines whose text changed on purpose say so in
 *   their test: the retention schedule line (no zone id, the cap with its unit) and the waiting-cap line (a unit that survives the
 *   redactor).
 * - **Leaks:** the design's samples through the real writer; the folder check's provider answer never carries its message.
 * - **Long numbers:** a size or a time that is 7 digits or more survives the writer's redactor.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RescueSafeLogGoldenTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        LogSalt.resetForTest()
        LogSalt.install("0123456789abcdef0123")
        File(context.filesDir, "usb_debugging_events.txt").delete()
    }

    @After
    fun tearDown() {
        LogSalt.resetForTest()
        Vocabulary.resetForTest()
    }

    private fun text(t: RescueLines, vararg args: Arg) = SafeLine.of(t, *args).render()
    private fun word(t: RescueLines) = Arg.line(SafeLine.of(t))
    private fun rword(t: RepairLines) = Arg.line(SafeLine.of(t))

    private val rec = "20261106_100000.000+0200_in_Dana Cohen.ogg"
    private val recText = "stamp=20261106100000000.ogg dir=in"

    @Test
    fun theRetentionLinesRenderTheirOldBytes() {
        // The line tools/device-checks/g01-merge.sh greps: its bytes are the contract.
        assertEquals(
            "retention: sweep ran (deletedLocal=2 deletedDrive=1 deletedByCap=0, kept for Drive=3) stopped=false: stamp=20261106100000000.ogg",
            text(RescueLines.RETENTION_SWEEP_RAN, Arg.count(2), Arg.count(1), Arg.count(0), Arg.count(3), Arg.flag(false), Arg.line(com.baba.callvault.data.recordings.RemovedStamps.of(listOf(rec)))),
        )
        assertEquals(
            "retention: sweep ran (deletedLocal=2 deletedDrive=1 deletedByCap=null, kept for Drive=3) stopped=true: none",
            text(RescueLines.RETENTION_SWEEP_RAN_CAP_UNKNOWN, Arg.count(2), Arg.count(1), Arg.count(3), Arg.flag(true), Arg.line(com.baba.callvault.data.recordings.RemovedStamps.of(emptyList()))),
        )
        assertTrue(Regex("""retention: sweep ran \(deletedLocal=[1-9]""").containsMatchIn(text(RescueLines.RETENTION_SWEEP_RAN, Arg.count(2), Arg.count(0), Arg.count(0), Arg.count(0), Arg.flag(false), Arg.line(com.baba.callvault.data.recordings.RemovedStamps.of(emptyList())))))
        assertEquals("retention: sweep cancelled (no age period and no size cap)", text(RescueLines.RETENTION_CANCELLED))
        assertEquals(
            "retention: freeze seen in the last 30 days; foreground on",
            text(RescueLines.RETENTION_FREEZE, word(RescueLines.RETENTION_FOREGROUND_ON)),
        )
        assertEquals(
            "retention: freeze seen in the last 30 days; foreground refused (SecurityException)",
            text(RescueLines.RETENTION_FREEZE, Arg.line(SafeLine.of(RescueLines.RETENTION_FOREGROUND_REFUSED, Arg.failure(SecurityException("Dana Cohen"))))),
        )
        assertEquals(
            "retention: scheduler: next run was 45 min from the chosen time (WorkManager dates each period from the end of the last run) → re-anchored, next run in 12 min",
            text(RescueLines.RETENTION_REANCHORED, Arg.count(45), Arg.count(12)),
        )
    }

    /** On purpose a new text: the zone id is a place, so it is not written (the words "time or zone changed" still say it), and the cap carries its unit. */
    @Test
    fun theScheduleLineKeepsTheNumbersAndDropsTheZoneId() {
        assertEquals(
            "retention: sweep re-scheduled (time or zone changed) signature=7:30/local30/drive0/cap 5368709120 bytes, first run in 123 min",
            text(
                RescueLines.RETENTION_RESCHEDULED, word(RescueLines.RETENTION_WHY_ZONE), Arg.count(7), Arg.count(30), Arg.count(30), Arg.count(0),
                Arg.bytes(5_368_709_120L), Arg.count(123),
            ),
        )
    }

    @Test
    fun theRescueLinesRenderTheirOldBytes() {
        assertEquals(
            "cut-off rescue: the file queued for an instant rescue ($recText) is no longer staged; another run published it, or it is gone",
            text(RescueLines.CUTOFF_INSTANT_NOT_STAGED, Arg.recording(rec)),
        )
        assertEquals(
            "staging file $recText: 4096 bytes, 93s old, note=true",
            CutOffRescuePolicy.stagedFileLine(rec, 4096L, 93_400L, true).render(),
        )
        assertEquals("cut-off rescue: $recText holds no audio (0 bytes, under 1024); removed, not published", text(RescueLines.CUTOFF_NO_AUDIO, Arg.recording(rec), Arg.bytes(0), Arg.bytes(1024)))
        assertEquals(
            "cut-off rescue: the stopped recording $recText is deferred until it has been quiet 15 s (quiet 3 s so far)",
            text(RescueLines.CUTOFF_DEFERRED_QUIET, Arg.recording(rec), Arg.seconds(15), Arg.seconds(3)),
        )
        assertEquals(
            "cut-off rescue: $recText matches no call in the call log (an app call never does); saved in full, so the status card gets no update for it yet",
            text(RescueLines.CUTOFF_NO_CALL_MATCH, Arg.recording(rec), word(RescueLines.CUTOFF_NO_CALL_APP_NOTE), word(RescueLines.CUTOFF_NO_CALL_FULL_NOTE)),
        )
        assertEquals("cut-off rescue: $recText matches no call in the call log", text(RescueLines.CUTOFF_NO_CALL_MATCH, Arg.recording(rec), word(RescueLines.CUTOFF_NOTHING), word(RescueLines.CUTOFF_NOTHING)))
        assertEquals(
            "temp sweep: removed 1 merge temp(s) from staging and 2 merge download(s) from cache (3000000 bytes); 4 staged recording(s) with no note kept (5000000 bytes)",
            text(RescueLines.TEMP_SWEEP_REMOVED, Arg.count(1), Arg.count(2), Arg.bytes(3_000_000), Arg.count(4), Arg.bytes(5_000_000)),
        )
        assertEquals("temp sweep: staging register rows=5 deleted=1 finished=1 kept=2 dropped=1 left=0", StagingLeftoverSweep.Report(5, 1, 1, 2, 1, 0).line.render())
        assertEquals("EXEMPTED", CutOffRescueWorker.standbyBucketName(5).render())
        assertEquals("unknown(99)", CutOffRescueWorker.standbyBucketName(99).render())
        assertEquals("cut-off rescue job started (standby bucket RARE)", text(RescueLines.CUTOFF_JOB_STARTED, Arg.line(CutOffRescueWorker.standbyBucketName(40))))
        assertEquals("saved call: length of $recText read as 0 ms; not stored, the list shows the call log's length until the file is read", text(RescueLines.CUTOFF_LENGTH_NOT_STORED, Arg.recording(rec), Arg.ms(0)))
        assertTrue(text(RescueLines.CUTOFF_CALL_END_NOT_QUEUED, Arg.failure(IOException("x"))).startsWith("cut-off rescue: could not queue the call-end check IOException"))
    }

    @Test
    fun theSavedStepsLineKeepsEveryStepsResult() {
        val saved = SavedCallSteps.Saved(rec, android.net.Uri.parse("content://x/y"), "audio/ogg", 10L, null, SavedCallSteps.Kind.CUT_OFF, held = false, cut = null)
        val ok = linkedMapOf("sidecar" to "ok", "transcribe" to "-", "waveform" to "ok", "length" to "ok", "health" to "-", "route" to "FAILED(IllegalStateException)")
        val report = SavedCallSteps.StepsReport(ok, mapOf("route" to IllegalStateException::class)).copy()
        assertEquals(
            "saved-steps: $recText kind=CUT_OFF held=false sidecar=ok transcribe=- waveform=ok length=ok health=- route=FAILED(IllegalStateException)",
            report.line(saved, heldIgnored = false).render(),
        )
        assertEquals("saved-steps: held ignored for kind=FINISHED", text(RescueLines.SAVED_STEPS_HELD_IGNORED, Arg.code(SavedCallSteps.Kind.FINISHED)))
    }

    @Test
    fun theWaitingLinesRenderTheirOldBytes() {
        val phone = WaitingRecordings.Kind.PHONE_CALL.arg()
        assertEquals(
            "phone call: recording folder not usable (its file could not be created); recording into CallVault's own storage, to save into a folder later: $recText",
            text(RescueLines.WAITING_CREATED, phone, word(RescueLines.WAITING_WHY_FILE), Arg.recording(rec))
        )
        assertEquals(
            "app call kept in CallVault until a recording folder is usable: $recText size=1234567 bytes; waiting now: 2 calls, 2469134 bytes",
            text(RescueLines.WAITING_KEPT, WaitingRecordings.Kind.APP_CALL.arg(), Arg.recording(rec), Arg.bytes(1_234_567), Arg.count(2), Arg.bytes(2_469_134)),
        )
        assertEquals(
            "cut-off recording: it does not play (not finished); moved into waiting storage to save later: $recText size=7 bytes",
            text(RescueLines.WAITING_ADOPT_MOVED, WaitingRecordings.Kind.CUT_OFF.arg(), Arg.line(SafeLine.of(RescueLines.WAITING_WHY_NOT_PLAYABLE)), Arg.recording(rec), Arg.bytes(7), word(RescueLines.CUTOFF_NOTHING)),
        )
        assertEquals(
            "waiting recording $recText does not play (it was not finished); kept here, not saved to the folder; repair state failed:TOO_SLOW",
            text(RescueLines.WP_NOT_PLAYABLE, Arg.recording(rec), com.baba.callvault.system.storage.repair.RepairLogArgs.state("failed:TOO_SLOW")),
        )
        assertEquals(
            "waiting recording $recText does not play (it was not finished); kept here, not saved to the folder; repair state not queued",
            text(RescueLines.WP_NOT_PLAYABLE, Arg.recording(rec), com.baba.callvault.system.storage.repair.RepairLogArgs.state(null)),
        )
        assertEquals(
            "waiting call saved into the folder: $recText size=9 bytes; library entry FAILED: IOException; its private copy could not be removed",
            text(
                RescueLines.WP_SAVED, Arg.recording(rec), Arg.bytes(9), Arg.line(SafeLine.of(RescueLines.WP_LIBRARY_FAILED, Arg.cls(IOException::class))),
                word(RescueLines.WP_COPY_NOT_REMOVED),
            ),
        )
    }

    @Test
    fun theWaitingKindAndReasonStringFormsMapToTheSameWords() {
        assertEquals(WaitingRecordings.Kind.PHONE_CALL, WaitingRecordings.Kind.of("phone call"))
        assertEquals(WaitingRecordings.Kind.APP_CALL, WaitingRecordings.Kind.of("app call"))
        assertEquals(WaitingRecordings.Kind.CUT_OFF, WaitingRecordings.Kind.of("cut-off recording"))
        assertEquals(WaitingRecordings.Kind.UNFINISHED, WaitingRecordings.Kind.of("unfinished recording"))
        assertEquals("not usable", WaitingRecordings.folderWhy(null).render())
        assertEquals("the folder is not writable", WaitingRecordings.whyOf("the folder is not writable").render())
    }

    @Test
    fun anUnknownKindStringIsAClosedWordNeverAThrow() {
        assertEquals(WaitingRecordings.Kind.UNKNOWN, WaitingRecordings.Kind.of("a typo"))
        assertEquals("unknown kind", SafeLine.of(RescueLines.WAITING_WHY_PROBLEM, WaitingRecordings.Kind.UNKNOWN.arg()).render())
    }

    @Test
    fun theStringReasonShimNeverPutsOurOwnTextThroughASkeleton() {
        // SafHelper.folderProblem's catch branch returns OUR failure-class text; it must come out as a closed word, never a skeleton of it.
        val ours = "SecurityException (errno 13 EACCES)"
        assertEquals("the folder had a problem", WaitingRecordings.whyOf(ours).render())
        assertEquals("the folder had a problem", WaitingRecordings.whyOf("IllegalStateException").render())
        assertEquals("no folder given", WaitingRecordings.whyOf("no folder given").render())
    }

    @Test
    fun theTypedFolderProblemCarriesTheFailureNotTheMessage() {
        assertEquals("no folder given", SafHelper.folderProblemLine(context, null)!!.render())
        // A URI that is not a tree URI makes DocumentFile.fromTreeUri throw: the failure is shaped (class), its message is gone.
        val line = SafHelper.folderProblemLine(context, android.net.Uri.parse("content://some.provider/not-a-tree"))!!.render()
        assertTrue(line, line.startsWith("IllegalArgumentException"))
        assertFalse(line, line.contains("Invalid", ignoreCase = true))
        assertEquals("the String form is unchanged", "IllegalArgumentException", SafHelper.folderProblem(context, android.net.Uri.parse("content://some.provider/not-a-tree")))
    }

    @Test
    fun aFolderVolumeInAndroidsUnknownStateIsSaidAsUnknown() {
        assertEquals("unknown", SafeLine.of(RescueLines.WAITING_WHY_PROBLEM, RecordingFolderCheck.volumeArgForTest(android.os.Environment.MEDIA_UNKNOWN)).render())
        assertEquals("an unlisted state", SafeLine.of(RescueLines.WAITING_WHY_PROBLEM, RecordingFolderCheck.volumeArgForTest("something new")).render())
    }

    @Test
    fun theWaitingCapLineKeepsItsNumberUnderTheRedactor() {
        val line = SafeLine.of(RescueLines.WAITING_REFUSED_FULL, WaitingRecordings.Kind.PHONE_CALL.arg(), word(RescueLines.WAITING_WHY_NOT_USABLE), Arg.bytes(WaitingPolicy.CAP_BYTES))
        CallEndLog.record(context, line)
        AlwaysOnWriter.drainForTest()
        val written = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(written, written.contains("waiting calls reached their 1073741824 bytes cap; not recorded"))
        assertFalse(written, written.contains("PHONE"))
    }

    @Test
    fun theFolderCheckLineKeepsItsValuesAndNeverTheProviderMessage() {
        val failure = IOException("Missing file for primary:Dana Cohen at /storage/emulated/0/Dana Cohen")
        val answer = SafeLine.of(RescueLines.FOLDER_PROVIDER_NO_SUCH, Arg.failure(failure))
        val evidence = SafeLine.of(RescueLines.FOLDER_EV_GRANT_STORAGE, Arg.flag(true), word(RescueLines.FOLDER_VOLUME_MOUNTED), Arg.line(answer), Arg.line(SafeLine.of(RescueLines.CUTOFF_NOTHING)))
        val line = SafeLine.of(
            RescueLines.FOLDER_CHECK_LINE, word(RescueLines.FOLDER_TRIGGER_APP_START), Arg.code(FolderReading.Kind.MISSING), Arg.line(evidence),
            Arg.line(SafeLine.of(RescueLines.FOLDER_VERDICT_LOOKING_AGAIN, Arg.seconds(30))),
        ).render()
        assertTrue(line, line.startsWith("check (app start): MISSING [grant held=true, storage=mounted; provider: no such folder (IOException"))
        assertTrue(line, line.endsWith("] -> not confirmed yet, looking again in 30 s"))
        listOf("Dana", "Cohen", "/storage", "Missing file").forEach { assertFalse("$it in $line", line.contains(it)) }
        assertEquals("check (periodic): OK [exists and writable] -> usable", text(RescueLines.FOLDER_CHECK_LINE, word(RescueLines.FOLDER_TRIGGER_PERIODIC), Arg.code(FolderReading.Kind.OK), Arg.line(SafeLine.of(RescueLines.FOLDER_EV_USABLE)), word(RescueLines.FOLDER_VERDICT_USABLE)))
    }

    @Test
    fun theFolderPathLookSaysWhatItSawAndNamesOnlyStandardFolders() {
        val root = java.nio.file.Files.createTempDirectory("rescue-path").toFile()
        File(root, "Download").mkdirs()
        File(root, "DCIM").mkdirs()
        File(root, "Pictures").mkdirs()
        val gone = com.baba.callvault.system.storage.FolderPathLook.look(root, "Recordings/Dana Cohen")
        assertEquals(PathLook.ABSENT, gone.look)
        assertEquals("path not there; Download+DCIM seen beside it", gone.evidence.render())
        assertFalse(gone.evidence.render(), gone.evidence.render().contains("Dana"))
        assertEquals("path exists", com.baba.callvault.system.storage.FolderPathLook.look(root, "Download").evidence.render())
        root.deleteRecursively()
    }

    @Test
    fun theRepairLineRendersItsOldBytesAndNeverWritesTheId() {
        val outcome = RepairOutcome(
            RepairOutcome.Result.REPAIRED_UNVERIFIED, format = "mp4", src = "hybrid", cfg = "reference", rateDecided = true, lengthMs = 61_000, samples = 1500,
            keptMs = 32_000, lostBytes = 12, payloadBytes = 123_456_789, decodeErrors = 0, decodeStats = "good=1499/1500 out=48000/2",
            mismatch = "reason=decode frame=3 good=2/10 err=1 out=48000/2",
        )
        val line = outcome.line(rec, "7b1f3c2e-0000-4000-8000-123456789abc", 45_000L, 2).render()
        assertTrue(line, line.startsWith("repair: $recText id=k:"))
        assertTrue(
            line,
            line.endsWith(
                " fmt=mp4 src=hybrid cfg=reference rate=decided L_ms=61000 samples=1500 kept_ms=32000 lost_bytes=12 payload_bytes=123456789 decode_err=0 " +
                    "result=REPAIRED_UNVERIFIED decode good=1499/1500 out=48000/2 journal_mismatch reason=decode frame=3 good=2/10 err=1 out=48000/2 elapsed_ms=45000 attempt=2",
            ),
        )
        assertFalse(line, line.contains("7b1f3c2e") || line.contains("123456789abc"))
        val failed = RepairOutcome(RepairOutcome.Result.FAILED, RepairOutcome.Reason.NO_CONFIG, format = "mp4", src = "parser")
        assertTrue(failed.line(rec, "id", 1L, 1).render().contains("result=FAILED(NO_CONFIG)"))
        assertTrue(outcome.line(rec, "id", 1L, 1, waiting = true).render().contains("result=WAIT"))
        assertTrue(RepairOutcome(RepairOutcome.Result.FAILED, mismatch = "journal_short=77").line(rec, "id", 1L, 1).render().contains(" journal_mismatch journal_short=77 "))
    }

    @Test
    fun theRepairLineSurvivesTheWriterWithItsLongNumbers() {
        val outcome = RepairOutcome(RepairOutcome.Result.REPAIRED, format = "ogg", payloadBytes = 123_456_789, lostBytes = 0, lengthMs = 3_600_000, keptMs = 3_600_000)
        CallEndLog.record(context, outcome.line(rec, "id", 480_000L, 1))
        AlwaysOnWriter.drainForTest()
        val written = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(written, written.contains("payload_bytes=123456789"))
        assertTrue(written, written.contains("L_ms=3600000"))
        assertFalse(written, written.contains("REDACTED") || written.contains("PHONE"))
    }

    @Test
    fun theScanLinesRenderTheirOldBytes() {
        val report = RepairScan.Report(checked = 2, broken = emptyList(), skippedCloud = 2, skippedUnknown = 0, stoppedBy = null)
        assertEquals("scan: checked=2 broken=0 skipped_cloud=2 skipped_unknown=0 stopped=none", report.line().render())
        assertEquals("scan: checked=2 broken=0 skipped_cloud=2 skipped_unknown=0 stopped=timeouts", report.copy(stoppedBy = "timeouts").line().render())
        val state = RepairScanStateEntry(completedAt = 9L, restarts = 3, skipped = "timeout\ta.m4a\nunreadable\tb.m4a\nnot_queued\tc.m4a\ntimeout\td.m4a")
        assertEquals(
            "scan: done after 3 restarts; 4 file(s) skipped as never readable not_queued=1 timeout=2 unreadable=1; they stay as they are and are not scanned again",
            RepairScan.skippedLine(state)!!.render(),
        )
    }

    @Test
    fun theStagedPublishLinesRenderTheirOldBytes() {
        assertEquals(
            "publish: an earlier save cannot be read back to compare it; the private copy is kept for a later try",
            text(RescueLines.PUB_KEPT_PRIVATE, Arg.line(SafeLine.of(RescueLines.PUB_KEEP_AN_EARLIER_SAVE_CANNOT_BE_READ))),
        )
        assertEquals("publish: provider reports no type after rename", text(RescueLines.PUB_PROVIDER_REPORTS, word(RescueLines.PUB_NO_TYPE)))
    }

    @Test
    fun theStagingRegisterAndKeepAndUnstarLinesRenderTheirOldBytes() {
        assertEquals(
            "publish: the staging register could not be read 3 times; it was moved aside and a new one started with 2 rows it could still read",
            text(RescueLines.REGISTER_BROKEN_MOVED, Arg.count(3), Arg.count(2)),
        )
        assertEquals("keep: 4 sidecar(s) not read this run; their calls are kept until they are", text(RescueLines.KEEP_UNREAD, Arg.count(4)))
        assertEquals("unstar: asked (verdict=SAFE)", text(RescueLines.UNSTAR_ASKED, Arg.code(UnstarRisk.Kind.SAFE)))
        assertEquals("unstar: failed (IllegalStateException)", text(RescueLines.UNSTAR_FAILED, Arg.cls(IllegalStateException())))
    }

    @Test
    fun theDriveJournalCopyLinesRenderTheirOldBytes() {
        assertEquals(
            "copy of $recText: an existing document reports 0 bytes (12 min old); left alone, not settled for certain",
            text(RescueLines.SAF_ZERO_BYTES, Arg.recording(rec), Arg.line(SafeLine.of(RescueLines.SAF_AGE_MIN, Arg.count(12)))),
        )
        assertEquals(
            "copy of $recText: publishing failed (IOException); the whole staged copy is kept for the next attempt".substringBefore("(IOException"),
            text(RescueLines.SAF_PUBLISH_FAILED, Arg.recording(rec), Arg.failure(IOException("x"))).substringBefore("(IOException"),
        )
    }

    @Test
    fun theDesignsLeakSamplesNeverReachTheAlwaysOnFile() {
        val asset = File(GuardKit.moduleDir, "src/main/assets/safelog_vocabulary.txt").readBytes()
        Vocabulary.install(Vocabulary.fromAsset(asset))
        val samples = listOf("20261106_100000.000+0200_in_Dana Cohen.ogg", "Dr.Cohen", "20261106_100000.000+0200_voip-DanaBank.ogg", "a.Levi")
        for (s in samples) {
            CallEndLog.record(context, SafeLine.of(RescueLines.CUTOFF_OBSERVED, Arg.recording(s), Arg.count(1)))
            CallEndLog.record(context, SafeLine.of(RescueLines.WAITING_KEPT, WaitingRecordings.Kind.PHONE_CALL.arg(), Arg.recording(s), Arg.bytes(1), Arg.count(1), Arg.bytes(1)))
            CallEndLog.record(context, outcomeLine(s))
        }
        CallEndLog.record(context, SafeLine.of(RescueLines.TEMP_SWEEP_FAILED, Arg.failure(IOException("write /storage/emulated/0/Dana Cohen/x.ogg", android.system.ErrnoException("write", android.system.OsConstants.ENOSPC)))))
        AlwaysOnWriter.drainForTest()
        val written = UsbDebuggingEvents.readForReport(context).orEmpty()
        listOf("Dana", "Cohen", "Levi", "DanaBank", "/storage").forEach { assertFalse("$it in $written", written.contains(it, ignoreCase = true)) }
        assertTrue(written, written.contains(recText))
        assertTrue(written, written.contains("errno 28 ENOSPC"))
    }

    private fun outcomeLine(name: String): SafeLine = RepairOutcome(RepairOutcome.Result.PLAYS_AS_IS, format = "ogg").line(name, "x", 1L, 1)

    @Test
    fun noRescueFileMentionsTheLegacyMarkerExceptTheOnesThatCallAnotherBatchsString() {
        val batch = File(GuardKit.moduleDir, "src/test/resources/guard-sites/G12B2-batches.tsv").readLines()
            .filter { it.startsWith("S2\t") }.map { it.substringAfter('\t') }
        val files = batch.filter { it.endsWith(".kt") } + listOf(
            "StagedPublish", "SafHelper", "StorageUsage", "WaitingRecordings", "WaitingPublisher", "StagingLeftoverSweep", "RescuedDuration", "WorkerGapLog",
            "CallGuard", "RecordingFolderCheck", "FolderCheckPolicy", "FolderPathLook", "CutOffRescuePolicy",
        ).map { "system/storage/$it.kt" }
        // CutOffRescueWorker settles the orphan recorder through OrphanRecorderSession's String trigger (R3's); WorkerGapLog and
        // WaitingRecordings keep a String form, marked, for the callers that have not moved (R2, R3, F-end).
        val waiting = setOf("system/storage/CutOffRescueWorker.kt", "system/storage/WorkerGapLog.kt", "system/storage/WaitingRecordings.kt")
        val offenders = files.filter { path ->
            val f = File(GuardKit.moduleDir, "src/main/java/com/baba/callvault/$path")
            f.isFile && path !in waiting && f.readText().lines().any { it.startsWith("@file:OptIn") && it.contains("LegacyAlwaysOnLine") }
        }
        assertEquals(emptyList<String>(), offenders)
    }
}
