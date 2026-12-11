/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.SyncScheduleMode
import com.baba.callvault.guards.GuardKit
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.system.storage.DriveCopyProtocol.ProofMode
import com.baba.callvault.system.storage.DriveCopyProtocol.Verify
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.LogSalt
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.Vocabulary
import com.baba.callvault.utils.safelog.templates.DriveLines
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #484, batch S1 (design W3-G12B2 §10, §8 "same values, same bytes"): the Drive journal's lines as typed templates.
 * - **Goldens:** every moved line renders the text it had as a String, written out literally here. Where a line is built by a
 *   helper (the schedule signature, the gap line, the pace, the step timings, the "still loading" reason, the move report),
 *   the helper is compared with the old code's text for the same inputs.
 * - **Leaks:** the design's samples through the real [DriveCopyJournal] sink and the typed doors.
 * - **Closed:** no S1 file mentions the legacy marker any more.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DriveSafeLogGoldenTest {

    @get:Rule val dbRule = IsolatedDbRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        LogSalt.resetForTest()
        LogSalt.install("0123456789abcdef0123")
    }

    @After
    fun tearDown() {
        LogSalt.resetForTest()
        Vocabulary.resetForTest()
    }

    private fun text(t: DriveLines, vararg args: Arg) = SafeLine.of(t, *args).render()
    private fun word(t: DriveLines) = Arg.line(SafeLine.of(t))

    private val rec = "20261106_100000.000+0200_in_Dana Cohen.ogg"
    private val recText = "stamp=20261106100000000.ogg dir=in"
    private val drive = DriveLogArgs.where(DriveLogArgs.DRIVE_PROCESS)

    /** A memory fragment with fixed numbers: the text the old `DriveDiagnostics.memory` printed for them. */
    private fun memory() = Arg.line(SafeLine.of(DriveLines.MEMORY, Arg.count(1), Arg.count(2), Arg.flag(false), Arg.count(3), Arg.count(4), Arg.count(5)))
    private val memoryText = "avail=1MB of 2MB, lowMemory=false (threshold 3MB), heap=4/5MB"

    @Test
    fun theSweepLinesRenderTheirOldBytes() {
        assertEquals("an earlier run's Stop for now was still set; cleared for this run", text(DriveLines.SWEEP_STOP_STILL_SET))
        assertEquals(
            "sweep begin: attempt 2, target=DRIVE, deleteLocal=true, constraints met (network CONNECTED required), network: wifi internet=true validated=true metered=false; " +
                "Drive folder none: no folder set; device folder none: no folder set; $memoryText",
            text(
                DriveLines.SWEEP_BEGIN, Arg.count(2), Arg.code(StorageTarget.DRIVE), Arg.flag(true),
                Arg.line(SafeLine.of(DriveLines.NETWORK, word(DriveLines.W_WIFI), Arg.flag(true), Arg.flag(true), Arg.flag(false))),
                Arg.line(DriveDiagnostics.uriTag(null)), Arg.line(SafeLine.of(DriveLines.PERM_NO_FOLDER)),
                Arg.line(DriveDiagnostics.uriTag(null)), Arg.line(SafeLine.of(DriveLines.PERM_NO_FOLDER)), memory(),
            ),
        )
        assertEquals(
            "sweep end: result=retry (attempt 3) after 1200ms",
            text(DriveLines.SWEEP_END, Arg.line(SafeLine.of(DriveLines.SWEEP_RESULT_RETRY, Arg.count(3))), Arg.ms(1200)),
        )
        assertEquals("sweep cancelled after 50ms: stopReason=3, attempt 2", text(DriveLines.SWEEP_CANCELLED, Arg.ms(50), Arg.status(3), Arg.count(2)))
        assertEquals(
            "sweep crashed after 50ms: IOException; will retry",
            text(DriveLines.SWEEP_CRASHED, Arg.ms(50), Arg.failure(java.io.IOException("x")), word(DriveLines.W_WILL_RETRY)),
        )
        assertEquals("sweep skipped: folder not configured (device folder set=true, Drive folder set=false)", text(DriveLines.SWEEP_SKIPPED_NOT_CONFIGURED, Arg.flag(true), Arg.flag(false)))
        assertEquals("sweep skipped: the device recording folder is not accessible (document=false)", text(DriveLines.SWEEP_SKIPPED_NOT_ACCESSIBLE, Arg.flag(false)))
        assertEquals(
            "list reply read: 12 entries from the :drive process (through a file) after 340ms",
            text(DriveLines.SWEEP_LIST_READ, Arg.count(12), drive, word(DriveLines.W_THROUGH_A_FILE), Arg.ms(340)),
        )
        assertEquals(
            "the :drive process did not answer: it died or failed (after 15ms)",
            text(DriveLines.SWEEP_LIST_NO_ANSWER, drive, word(DriveLines.W_IT_DIED_OR_FAILED), Arg.ms(15)),
        )
        // Any template with a number stands in for a failure reason here: the list is joined with " | ".
        val failures = listOf(SafeLine.of(DriveLines.LIST_OK, Arg.count(1)), SafeLine.of(DriveLines.LIST_OK, Arg.count(2)))
        assertEquals(
            "sweep not started: the copier could not list the Drive folder in 2 tries (LIST ok, 1 entries | LIST ok, 2 entries); copier process alive=true, $memoryText. Retry 3 of 8 in about 4 min.",
            text(
                DriveLines.SWEEP_NOT_STARTED_LIST, Arg.count(2), Arg.list(failures.map { Arg.line(it) }, ListSep.BAR),
                Arg.line(SafeLine.of(DriveLines.ARG_ONLY, Arg.flag(true))), memory(),
                Arg.line(SafeLine.of(DriveLines.SWEEP_LIST_RETRY, Arg.count(3), Arg.count(8), Arg.count(4))),
            ),
        )
        assertEquals("drive folder listed: 5 entries in 900ms (incl. start-up), via the :drive process", text(DriveLines.SWEEP_FOLDER_LISTED, Arg.count(5), Arg.ms(900), drive))
        assertEquals(
            "not copied to Drive: $recText holds no audio (100 bytes, under 256)",
            text(DriveLines.SWEEP_NOT_COPIED_STUB, Arg.recording(rec), Arg.bytes(100), Arg.bytes(CutOffRescuePolicy.NO_AUDIO_BELOW_BYTES)),
        )
        assertEquals(
            "sweep start: 3 to copy, ready after 40ms (Drive folder holds 9), skipped 1 empty and 2 no-audio stub(s), copying in the :drive process",
            text(DriveLines.SWEEP_START, Arg.count(3), Arg.ms(40), Arg.count(9), Arg.count(1), Arg.count(2)),
        )
        assertEquals(
            "copy $recText 2048B total=70ms create=1ms copy=2ms -> copied",
            text(
                DriveLines.SWEEP_COPY_RESULT, Arg.recording(rec), Arg.bytes(2048), Arg.ms(70),
                Arg.line(DriveCopyProtocol.stepsLine(arrayOf("create", "copy"), longArrayOf(1, 2))), word(DriveLines.COPY_KIND_COPIED),
            ),
        )
        assertEquals("pace 10 of 30, 12.5 files/min", text(DriveLines.SWEEP_PACE, Arg.count(10), Arg.count(30), DriveLogArgs.pace(10, 48_000)))
        assertEquals(
            "device copy of $recText KEPT: its origin is unknown; copied only",
            text(DriveLines.SWEEP_KEPT_COPIED_ONLY, Arg.recording(rec), word(DriveLines.SWEEP_WHY_ORIGIN_UNKNOWN)),
        )
        assertEquals(
            "sweep complete: copied=1 failures=2 skipped=3 stubs=4 deleteLocal=true deleted=5 kept=6 unverified=7 foreign=8 gone_by_user=9",
            text(DriveLines.SWEEP_COMPLETE, Arg.count(1), Arg.count(2), Arg.count(3), Arg.count(4), Arg.flag(true), Arg.count(5), Arg.count(6), Arg.count(7), Arg.count(8), Arg.count(9)),
        )
    }

    @Test
    fun theCopierAndClientLinesRenderTheirOldBytes() {
        assertEquals("copier bind: connected after 12ms", text(DriveLines.CLIENT_BIND_CONNECTED, Arg.ms(12)))
        assertEquals(
            "copier call failed: no reply to LIST within 20000ms (limit 15000ms) (copier process alive=false, $memoryText)",
            text(
                DriveLines.CLIENT_CALL_FAILED, Arg.line(SafeLine.of(DriveLines.CLIENT_WHY_TIMEOUT, word(DriveLines.W_LIST), Arg.ms(20000), Arg.ms(15000))),
                Arg.line(SafeLine.of(DriveLines.ARG_ONLY, Arg.flag(false))), memory(),
            ),
        )
        assertEquals("copier reply DROPPED: COPY call #4 got a reply numbered #3, which belongs to another call", text(DriveLines.CLIENT_REPLY_DROPPED, word(DriveLines.W_COPY), Arg.seq(4), Arg.seq(3)))
        assertEquals("copier service created (pid 1234), $memoryText", text(DriveLines.SERVICE_CREATED, Arg.pid(1234), memory()))
        assertEquals(
            "list reply serialised: 1000 bytes as a message, 5 entries, listing carried in a file of 2000 bytes",
            text(DriveLines.SERVICE_LIST_REPLY_FILE, Arg.count(1000), Arg.count(5), Arg.bytes(2000)),
        )
        assertEquals("copier: unknown message 9 -> refused", text(DriveLines.HANDLER_UNKNOWN_MESSAGE, Arg.count(9)))
        assertEquals(
            "copier: LIST failed after 12ms: folder not usable: the folder is not writable",
            text(
                DriveLines.HANDLER_LIST_FAILED_AFTER, Arg.ms(12),
                Arg.line(SafeLine.of(DriveLines.LIST_WHY_FOLDER_UNUSABLE, Arg.line(SafeLine.of(DriveLines.FOLDER_PROBLEM_NOT_WRITABLE)))),
            ),
        )
        assertEquals(
            "LIST failed: the list folder in noBackupFilesDir is not writable",
            text(DriveLines.LIST_FAILED, DriveLogArgs.listDirProblem("the list folder in noBackupFilesDir is not writable")),
        )
        assertEquals(
            "copier: PRESENCE answered GONE (exception: none) in 20ms",
            text(DriveLines.PRESENCE_ANSWERED, Arg.code(DriveCopyProtocol.Presence.GONE), word(DriveLines.W_NONE_WORD), Arg.ms(20)),
        )
        assertEquals(
            "copier: COPY done $recText FAILED (destination folder is not writable) in 30ms, Drive reports -1 bytes (asked 2 extra times)",
            text(
                DriveLines.COPY_DONE_RETRIED, Arg.recording(rec),
                Arg.line(SafeLine.of(DriveLines.COPY_KIND_FAILED, DriveLogArgs.copyFailure("destination folder is not writable"))), Arg.ms(30), Arg.bytes(-1), Arg.count(2),
            ),
        )
        assertEquals(
            "copier: VERIFY answered VERIFIED (unseekable) bytes_read=10 ms=5 mode=DOWNLOADED (debug fault none)",
            text(
                DriveLines.VERIFY_ANSWERED, Arg.code(Verify.VERIFIED), word(DriveLines.W_UNSEEKABLE), Arg.bytes(10), Arg.ms(5), Arg.code(ProofMode.DOWNLOADED),
                Arg.line(SafeLine.of(DriveLines.W_DEBUG_FAULT_SUFFIX, word(DriveLines.W_NONE_WORD))),
            ),
        )
    }

    @Test
    fun theProofAndBackupNoticeLinesRenderTheirOldBytes() {
        assertEquals("copy proof $recText: VERIFIED bytes_read=0 ms=15000 mode=DOWNLOADED", text(DriveLines.COPY_PROOF, Arg.recording(rec), Arg.code(Verify.VERIFIED), Arg.bytes(0L), Arg.ms(15000), Arg.code(ProofMode.DOWNLOADED)))
        assertEquals(
            "move proof $recText: UNKNOWN (TimedOut) bytes_read=0 ms=100 mode=STREAMED",
            text(
                DriveLines.MOVE_PROOF_ANSWER, Arg.recording(rec), Arg.code(Verify.UNKNOWN), word(DriveLines.W_EMPTY),
                Arg.line(SafeLine.of(DriveLines.MOVE_OUTCOME_SUFFIX, Arg.cls(DriveCopyClient.Outcome.TimedOut::class))), Arg.bytes(0L), Arg.ms(100), Arg.code(ProofMode.STREAMED),
            ),
        )
        assertEquals("move proofs=3 moved=1 different=0 gone=1 unknown=1 backoff=0", MoveProof.Report(proofs = 3, moved = 1, unknown = 1, gone = listOf(candidate())).line().render())
        assertEquals("move proofs=0 moved=0 different=0 gone=0 unknown=0 backoff=0 move_proof=postponed", MoveProof.Report(postponed = true).line().render())
        assertEquals("move proofs=1 moved=0 different=0 gone=0 unknown=0 backoff=0 stopped=budget", MoveProof.Report(proofs = 1, stoppedBy = "budget").line().render())
        assertEquals("move proofs=0 moved=0 different=0 gone=0 unknown=0 backoff=0 stopped=backoff_unreadable", MoveProof.Report(stoppedBy = "backoff_unreadable").line().render())
        assertEquals("drive catch-up: requeued=2 backoff=1 gone_by_user=0", DriveCatchUp.Report(2, 1, 0).line().render())
        assertEquals("device copy of $recText removed: the Drive app holds an identical copy, first seen 30 h ago", text(DriveLines.MOVE_REMOVED, Arg.recording(rec), Arg.count(30)))
        assertEquals(
            "user notice POSTED: Drive backup isn't working (NO_ANSWER); cause: the :drive process did not connect within 15000ms",
            text(DriveLines.BN_POSTED, Arg.code(DriveBackupNotice.Reason.NO_ANSWER), Arg.line(SafeLine.of(DriveLines.CLIENT_WHY_NO_CONNECT, Arg.ms(15000)))),
        )
        assertEquals(
            "of 3 recording(s) tried, 3 failed and nothing newer reached Drive; fruitless run 4 of 10, spell 26 h old (needs 24 h)",
            text(DriveLines.BN_WHY_COPIES, Arg.count(3), Arg.count(3), Arg.count(4), Arg.count(CloudCopyPolicy.MAX_ATTEMPTS), Arg.count(26), Arg.count(24)),
        )
        assertEquals(
            "$recText after the call: failed (the Drive copier process died); will retry (attempt 2 of 10)",
            text(DriveLines.RCW_RETRY, Arg.recording(rec), DriveLogArgs.copyFailure("the Drive copier process died"), Arg.count(2), Arg.count(CloudCopyPolicy.MAX_ATTEMPTS)),
        )
        assertEquals("retention: on-demand Drive proofs tried=5 proven=4 failed=1 over_budget=0", text(DriveLines.ON_DEMAND_PROOFS, Arg.count(5), Arg.count(4), Arg.count(1), Arg.count(0)))
        assertEquals("retention: kept device copies whose Drive copy was not confirmed this run: gone=1 changed=2 unknown=3", text(DriveLines.STILL_THERE_KEPT, Arg.count(1), Arg.count(2), Arg.count(3)))
        assertEquals("drive: upload again cleared 4 mark(s) at the user's tap", text(DriveLines.UPLOAD_AGAIN_CLEARED, Arg.count(4)))
        assertEquals(
            "drive: network rule changed (net-unmetered); queued copies cancelled=2 (the queue could not be read; the catch-up rebuilds the missing audio); sidecar copies left queued; catch-up asked",
            text(DriveLines.REQUEUE_NETWORK_RULE, word(DriveLines.W_NET_UNMETERED), Arg.count(2), word(DriveLines.REQUEUE_QUEUE_UNREADABLE)),
        )
    }

    private fun candidate() = MoveProof.Candidate("a.ogg", Uri.parse("content://x/a"), 1L, 1L, Uri.parse("content://y/a"), 1L, null)

    @Test
    fun aScheduleSignaturePrintsByteForByte() {
        val sigs = buildList {
            for (mode in listOf(SyncScheduleMode.DAILY, SyncScheduleMode.WEEKLY)) for (target in listOf(StorageTarget.BOTH, StorageTarget.DRIVE)) {
                for ((h, m) in listOf(0 to 0, 3 to 5, 15 to 45, 23 to 59)) for (net in listOf("net-connected", "net-unmetered")) {
                    add(SyncScheduler.signature(target, mode, h, m, 6, net))
                }
            }
        }
        for (sig in sigs) assertEquals(sig, SafeLine.of(DriveLines.ARG_ONLY, SyncScheduler.signatureArg(sig)).render())
        // A shape it does not know (an older version's) is never copied through as text.
        assertEquals("<signature>", SafeLine.of(DriveLines.ARG_ONLY, SyncScheduler.signatureArg("DAILY/BOTH/Dana Cohen")).render())
        assertEquals("<signature>", SafeLine.of(DriveLines.ARG_ONLY, SyncScheduler.signatureArg("NOPE/BOTH/03:05/net-connected")).render())
    }

    @Test
    fun theTypedGapLogWritesTheTextTheStringOneDid() {
        val typed = ArrayList<String>()
        var e = 1_000_000L
        var u = 500_000L
        val store = object : WorkerGapLog.FreezeStore {
            override fun seenAt(worker: String): Long? = null
            override fun mark(worker: String, at: Long) = Unit
        }
        val a = WorkerGapLog.typed("sync", { typed += it.render() }, store, elapsed = { e }, uptime = { u }, wall = { 1L })
        for (phase in listOf("copy", "proof", "copy")) {
            a.tick(phase)
            e += 100_000L; u += 90_000L
            a.tick(phase)
            e += 200_000L; u += 10_000L
            a.tick(phase)
        }
        a.finish()
        assertTrue(typed.isNotEmpty())
        assertEquals(
            listOf(
                "bg gap: worker=sync phase=copy gap_ms=100000 awake_ms=90000 in_call_ms=0 class=awake approx=yes",
                "bg gap: worker=sync phase=copy gap_ms=200000 awake_ms=10000 in_call_ms=0 class=asleep approx=yes",
                "bg gap: worker=sync phase=proof gap_ms=100000 awake_ms=90000 in_call_ms=0 class=awake approx=yes",
                "bg gap: worker=sync phase=proof gap_ms=200000 awake_ms=10000 in_call_ms=0 class=asleep approx=yes",
                "bg gap: worker=sync phase=copy gap_ms=100000 awake_ms=90000 in_call_ms=0 class=awake approx=yes",
                "bg gap: worker=sync summary gaps=6 logged=5 held_back=1 longest_ms=200000",
            ),
            typed,
        )
        assertTrue(typed.first(), typed.first().startsWith("bg gap: worker=sync phase=copy gap_ms=100000 awake_ms=90000 in_call_ms=0 class=awake approx=yes"))
    }

    @Test
    fun thePaceAndStepHelpersEqualTheOldText() {
        for ((files, ms) in listOf(10 to 48_000L, 3 to 7L, 1000 to 90_000_000L, 5 to 0L)) {
            assertEquals(DriveCopyJournal.pace(files, ms), SafeLine.of(DriveLines.ARG_ONLY, DriveLogArgs.pace(files, ms)).render())
        }
        val timings = CopyTimings()
        timings.add("resolve", 4); timings.add("create", 930); timings.add("copy", 4100); timings.add("rename", 12)
        val map = timings.asMap()
        assertEquals(timings.toString(), DriveCopyProtocol.stepsLine(map.keys.toTypedArray(), map.values.toLongArray()).render())
        assertEquals("", DriveCopyProtocol.stepsLine(emptyArray(), LongArray(0)).render())
        assertEquals("<step>=5ms", DriveCopyProtocol.stepsLine(arrayOf("Dana Cohen"), longArrayOf(5)).render())
    }

    @Test
    fun theStillLoadingReasonIsReadBackAsCounts() {
        val old = "${SafHelper.STILL_LOADING} after 8000ms (3 reads, 120 entries so far); a partial listing is not used"
        assertEquals(old, SafeLine.of(DriveLines.ARG_ONLY, DriveLogArgs.listingWhy(old)).render())
        assertEquals("no reason given", SafeLine.of(DriveLines.ARG_ONLY, DriveLogArgs.listingWhy(null)).render())
    }

    @Test
    fun theDiagnosticsFragmentsNeverCarryAFolderOrANameAndKeepTheirValues() {
        val tree = Uri.parse("content://com.google.android.apps.docs.storage/tree/Dana%20Cohen")
        val tag = DriveDiagnostics.uriTag(tree).render()
        assertTrue(tag, tag.startsWith("content://com.google.android.apps.docs.storage#k:"))
        assertFalse(tag, tag.contains("Dana", ignoreCase = true) || tag.contains("Cohen", ignoreCase = true))
        assertEquals("none", DriveDiagnostics.uriTag(null).render())
        assertEquals("no folder set", DriveDiagnostics.permission(context, null).render())
        assertTrue(DriveDiagnostics.memory(context).render().startsWith("avail="))
        assertTrue(DriveDiagnostics.copierAlive(context).render(), DriveDiagnostics.copierAlive(context).render().isNotEmpty())
    }

    @Test
    fun theCopierExitTimeSurvivesTheJournalRedactor() {
        val at = 1_764_316_800_123L
        val row = DriveDiagnostics.exitRow(at, SafeLine.of(DriveLines.EXIT_REASON_CODE, Arg.status(9)), 9, 100, 64, null)
        DriveCopyJournal.record(context, SafeLine.of(DriveLines.SWEEP_COPIER_EXITS, Arg.line(SafeLine.of(DriveLines.ARG_ONLY, Arg.list(listOf(Arg.line(row)), ListSep.SEMICOLON)))))
        val journal = DriveCopyJournal.readForReport(context).orEmpty()
        assertTrue(journal, journal.contains(at.toString()))
        assertFalse(journal, journal.contains("PHONE_REDACTED"))
    }

    @Test
    fun theDesignsLeakSamplesNeverReachTheDriveJournal() {
        val asset = File(GuardKit.moduleDir, "src/main/assets/safelog_vocabulary.txt").readBytes()
        Vocabulary.install(Vocabulary.fromAsset(asset))
        val samples = listOf("20261106_100000.000+0200_in_Dana Cohen.ogg", "Dr.Cohen", "20261106_100000.000+0200_voip-DanaBank.ogg", "a.Levi")
        for (s in samples) {
            DriveCopyJournal.record(context, DriveCopyHandler.caseOnlyNote(s, s.uppercase()))
            DriveCopyJournal.record(context, SafeLine.of(DriveLines.RCW_NOT_COPIED, Arg.recording(s), Arg.line(SafeLine.of(DriveLines.RCW_WHY_EMPTY, Arg.bytes(0)))))
        }
        // A reason that reaches the app as text, from the :drive process or another file: shaped, never copied.
        DriveCopyJournal.record(context, SafeLine.of(DriveLines.RCW_RETRY, Arg.recording(samples[0]), DriveLogArgs.copyFailure("the new copy of Dana Cohen.ogg was 5 of 9 bytes"), Arg.count(1), Arg.count(10)))
        DriveCopyJournal.record(context, SafeLine.of(DriveLines.SWEEP_LIST_NO_LISTING, DriveLogArgs.where("Dana's phone"), DriveLogArgs.listingWhy("the list file could not be read: IOException: /storage/Dana Cohen/x"), Arg.ms(5)))
        val journal = DriveCopyJournal.readForReport(context).orEmpty()
        listOf("Dana", "Cohen", "Levi", "DanaBank").forEach { assertFalse("$it in $journal", journal.contains(it, ignoreCase = true)) }
        assertTrue(journal, journal.contains("stamp=20261106100000000.ogg dir=in"))
        assertTrue(journal, journal.contains("<where>"))
    }

    @Test
    fun noDriveFileMentionsTheLegacyMarkerAnyMoreExceptTheOneThatCallsAnotherBatchsString() {
        val s1 = File(GuardKit.moduleDir, "src/test/resources/guard-sites/G12B2-batches.tsv").readLines()
            .filter { it.startsWith("S1\t") }.map { it.substringAfter('\t') }
        // The files the batch table does not name but the design gives to S1 (they carry no file header, only the annotation).
        val extra = listOf("CopyProof", "MoveProof", "MoveProofReader", "GoneUpload", "DriveCopierListing", "DriveDiagnostics", "DriveLogArgs").map { "system/storage/$it.kt" }
        // DriveCopyHandler calls SafHelper.copyFileToFolder (S2's), a String that S2 makes typed. Until then it keeps its one header,
        // and nothing else in it is legacy. DriveCatchUpWorker's other call, CallGuard.shouldSkip, has a typed form since R1 round 1b.
        val waitingForAnotherBatch = emptySet<String>() // S2 typed SafHelper.copyFileToFolder, so DriveCopyHandler lost its header
        val offenders = (s1 + extra).filter { path ->
            val text = File(GuardKit.moduleDir, "src/main/java/com/baba/callvault/$path").readText()
            if (path in waitingForAnotherBatch) text.lines().count { it.contains("LegacyAlwaysOnLine") } != 1 else text.contains("LegacyAlwaysOnLine")
        }
        assertEquals(emptyList<String>(), offenders)
    }
}
