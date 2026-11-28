package com.baba.callvault.data

import com.baba.callvault.data.recordings.DrivePresencePass
import com.baba.callvault.transcription.Interrupt
import com.baba.callvault.transcription.RunEngine
import com.baba.callvault.transcription.RunKind
import com.baba.callvault.transcription.RunToken
import com.baba.callvault.transcription.RunYield
import com.baba.callvault.transcription.RunnerSkipLines
import com.baba.callvault.transcription.TranscriptionCallOverlap
import com.baba.callvault.transcription.YieldReason
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B2 D1 (BabApps #484, design W3-G12B2 §7.4 and §10): the library, transcription and summary lines moved to [LibraryLines].
 * Each golden writes the OLD line out literally, so a template that drifts from what the line said before fails here.
 * The leak samples check that no name reaches a rendered line.
 */
class LibraryLinesGoldenTest {

    private fun line(t: LibraryLines, vararg args: Arg) = SafeLine.of(t, *args).render()

    // ---- same bytes as before ----

    @Test
    fun theUserSidecarBackoffLinesAreUnchanged() {
        assertEquals("user sidecar: writes are failing; retrying with a growing wait", line(LibraryLines.USERSIDECAR_FAILING))
        assertEquals("user sidecar: writes work again", line(LibraryLines.USERSIDECAR_WORKING_AGAIN))
        assertEquals("user sidecar: still failing; the next try waits 30 min", line(LibraryLines.USERSIDECAR_STILL_FAILING, Arg.count(30)))
    }

    @Test
    fun theDrivePresenceLineKeepsEveryFieldInItsOldOrder() {
        fun old(r: DrivePresencePass.Report) =
            "drive: presence pass rows=${r.rows} other_tree=${r.otherTree} listed=${r.listed} opened=${r.opened} gone=${r.gone} unknown=${r.unknown} " +
                "backoff=${r.backoff} marked=${r.marked} doubted=${r.doubted} stopped=${r.stop.word} postponed=${if (r.postponedMetered) "metered" else "none"}"
        val reports = listOf(
            DrivePresencePass.Report(),
            DrivePresencePass.Report(rows = 12, otherTree = 2, listed = "loading", stop = DrivePresencePass.Stop.LOADING),
            DrivePresencePass.Report(rows = 5, listed = "37", opened = 3, gone = 1, unknown = 1, backoff = 4, marked = 1, doubted = 2, stop = DrivePresencePass.Stop.CAP),
            DrivePresencePass.Report(rows = 1, listed = "none", postponedMetered = true, stop = DrivePresencePass.Stop.COPIER_FAILED),
        )
        reports.forEach { assertEquals(old(it), it.line()) }
        DrivePresencePass.Stop.values().forEach { stop ->
            val r = DrivePresencePass.Report(stop = stop)
            assertEquals("stop ${stop.name}", old(r), r.safeLine().render())
        }
    }

    @Test
    fun theYieldLinesAreUnchanged() {
        assertEquals(RunYield.LINE_MODE_2H, line(LibraryLines.YIELD_MODE_2H))
        assertEquals(RunYield.LINE_MODE_6H, line(LibraryLines.YIELD_MODE_6H))
        assertEquals(
            "yield read unread: mode,telephony,telecom",
            line(LibraryLines.YIELD_READ_UNREAD, Arg.list(listOf("mode", "telephony", "telecom").map { LibraryWords.signal(it) }, ListSep.COMMA_TIGHT)),
        )
    }

    @Test
    fun theRunnerSkipTemplatesCarryTheConstantsTheTestsLookFor() {
        assertTrue(line(LibraryLines.RUN_SKIPPED_DRIVE_ONLY, Arg.recording("x.ogg")).contains(RunnerSkipLines.DRIVE_ONLY))
        assertTrue(line(LibraryLines.RUN_SKIPPED_GONE, Arg.recording("x.ogg")).contains(RunnerSkipLines.GONE))
        assertTrue(line(LibraryLines.RUN_SKIPPED_CATALOG_UNREAD, Arg.recording("x.ogg")).contains(RunnerSkipLines.CATALOG_UNREAD))
    }

    @Test
    fun anInterruptReadsAsItsCodeDid() {
        assertEquals("Delete(TEXT)", Interrupt.Delete(Interrupt.Delete.Scope.TEXT).codeLine().render())
        assertEquals("Delete(RECORDING)", Interrupt.Delete(Interrupt.Delete.Scope.RECORDING).codeLine().render())
        assertEquals("UserStop", Interrupt.UserStop.codeLine().render())
        assertEquals("Yield(HOT)", Interrupt.Yield(YieldReason.HOT).codeLine().render())
        for (reason in listOf("worker stopped", "cancelled", "store unreadable", "SPURIOUS_ABORT", "KICK", "stopReason=4")) {
            assertEquals("SystemStop($reason)", Interrupt.SystemStop(reason).codeLine().render())
            assertEquals("SystemStop($reason)", Interrupt.SystemStop(reason).code)
        }
        // A reason that is not one of ours never reaches the line.
        assertEquals("SystemStop(other)", Interrupt.SystemStop("Dana Cohen").codeLine().render())
    }

    @Test
    fun aPassLabelReadsAsItDid() {
        val token = RunToken(RunKind.SWEEP, "a.ogg", RunEngine.ON_DEVICE)
        assertEquals("?/?", SafeLine.of(LibraryLines.RUN_LINE_NAMED, token.passLabelArg, Arg.count(0)).render().substringBefore(" ("))
        token.passIndex = 2
        token.passCount = 5
        assertEquals(token.passLabel, token.passLabelArg.render())
    }

    @Test
    fun aCallOverlapLineSaysTheModeAndNoName() {
        val out = TranscriptionCallOverlap.lineFor("20261128_120000.000+0200_in_Dana Cohen.ogg", android.media.AudioManager.MODE_IN_CALL)!!.render()
        assertTrue(out, out.endsWith("started while the phone is in call"))
        assertFalse(out, out.contains("Dana") || out.contains("Cohen"))
        assertTrue(TranscriptionCallOverlap.lineFor("a.ogg", 99)!!.render().endsWith("mode 99"))
    }

    @Test
    fun theCloudWordsComeFromOurTablesOnly() {
        assertEquals("none", LibraryWords.refusalToken(null).render())
        assertEquals("file_format", LibraryWords.refusalToken("file_format").render())
        assertEquals("codec+size", LibraryWords.refusalToken("codec+size").render())
        assertEquals("status_415", LibraryWords.refusalToken("status_415").render())
        assertEquals("other", LibraryWords.refusalToken("Dana's call.ogg").render())
        assertEquals("IllegalStateException", LibraryWords.className("IllegalStateException").render())
        assertEquals("other", LibraryWords.className("DanaException").render())
        assertEquals("container", LibraryWords.passMode("container").render())
        assertEquals("other", LibraryWords.passMode("Dana").render())
    @Test
    fun theSweepRetryJournalKeepsWhichModelWasMissing() {
        com.baba.callvault.transcription.model.TranscriptionModel.values().forEach { model ->
            val line = SafeLine.of(LibraryLines.TRANSCRIPTION_SWEEP_RETRY_QUEUED, com.baba.callvault.transcription.SweepRetryLines.modelMissing(model)).render()
            assertEquals("transcription sweep: retry queued as one-time work (model ${Arg.code(model).render()} not installed)", line)
            assertTrue(line, line.contains(Arg.code(model).render()))
        }
        assertEquals(
            "transcription sweep: retry queued as one-time work (a summary is running)",
            SafeLine.of(LibraryLines.TRANSCRIPTION_SWEEP_RETRY_QUEUED, LibraryWords.word(LibraryLines.RETRY_REASON_SUMMARY)).render(),
        )
    }

    }

    // ---- leak samples ----

    @Test
    fun noRecordingNameSurvivesInAnyTemplateThatTakesOne() {
        val name = Arg.recording("20261128_120000.000+0200_in_Dana Cohen.ogg")
        val oneName = listOf(
            LibraryLines.FORGOTTEN_DATA_NOT_SET_ASIDE, LibraryLines.FORGOTTEN_DATA_SET_ASIDE, LibraryLines.FORGOTTEN_ATTACHED,
            LibraryLines.RESCAN_AMBIGUOUS_COPY, LibraryLines.RESCAN_DATA_NOT_SET_ASIDE, LibraryLines.RESCAN_RENAME_TRANSCRIBING,
            LibraryLines.RESCAN_RENAME_NO_ROW, LibraryLines.RESCAN_RENAME_DATA_NOT_MOVED, LibraryLines.CATALOG_ORIGIN_CONFLICT,
            LibraryLines.CATALOG_OWN_WRITE_NOT_RECORDED, LibraryLines.VERIFY_STOP_AFTER_STORE, LibraryLines.VERIFY_PENDING_UNCONFIRMED,
            LibraryLines.VERIFY_SET_ASIDE, LibraryLines.VERIFY_SETTLE_STILL_PENDING, LibraryLines.RUN_SKIPPED_GONE, LibraryLines.RUN_NOT_STORED_DELETED_AFTER_REQUEST,
        )
        for (t in oneName) {
            val out = line(t, name)
            assertTrue("$t: $out", out.contains("stamp=20261128120000000.ogg dir=in"))
            assertFalse("$t: $out", out.contains("Dana") || out.contains("Cohen"))
        }
        val two = line(LibraryLines.APPJOIN_OFFERING, name, Arg.recording("20261128_120500.000+0200_voip-DanaBank.ogg"))
        assertFalse(two, two.contains("Dana") || two.contains("Cohen") || two.contains("Bank"))
        val relinked = line(LibraryLines.RESCAN_RELINKED, name, Arg.recording("Dr.Cohen"), Arg.count(2))
        assertEquals("Re-linked a renamed recording: stamp=20261128120000000.ogg dir=in is now ?.ext (2 sidecar(s) renamed)", relinked)
    }

    @Test
    fun aFailureShowsItsClassAndNeverItsMessage() {
        val failure = java.io.IOException("/storage/emulated/0/Recordings/Dana Cohen.ogg: No space left on device")
        val out = line(LibraryLines.RUN_OLD_SUMMARY_NOT_DELETED, Arg.recording("x.ogg"), Arg.failure(failure))
        assertTrue(out, out.contains("IOException"))
        assertFalse(out, out.contains("Dana") || out.contains("/storage"))
        val cls = line(LibraryLines.NOTE_JOURNAL_WRITE_FAILED, Arg.cls(failure))
        assertEquals("note journal write failed (IOException)", cls)
    }

    @Test
    fun aUserWriteFailureNamesTheKindByItsEnum() {
        assertEquals("user write failed: TAGS (IOException)", line(LibraryLines.USER_WRITE_FAILED_KIND, Arg.code(UserWrites.Kind.TAGS), Arg.cls(java.io.IOException())))
    }
}
