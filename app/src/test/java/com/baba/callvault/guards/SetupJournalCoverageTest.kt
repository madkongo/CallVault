package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G12-B2 SJ1 (BabApps #484, design W3-G12B2 §4.4): the first-run steps a stuck reporter's journal must show. Each step must be written by at
 * least one `SetupLog.x(...)` call whose arguments name one of the step's templates (matched by template NAME, so a rewording keeps the
 * step covered and a deleted line fails). A step that lives in SJ2's files is held to its not-yet-moved row in SetupDebugOnly.tsv instead,
 * so SJ2 cannot forget it: when SJ2 moves it, the step moves from [SJ2_STEPS] to [STEPS] and the test says so.
 */
class SetupJournalCoverageTest {

    /**
     * A step: the SJ1 file that writes it and the template names that file must ALL write inside a `SetupLog` call (round 2: each outcome of a
     * step is required, not one of a list, and the file is named, so a template written only elsewhere does not cover it).
     */
    class Step(val file: String, val templates: List<String>)

    object Steps {
        val STEPS: Map<String, Step> = linkedMapOf(
            "the mDNS search starts" to Step("integrations/adb/AdbMdns.kt", listOf("MDNS_DISCOVER_CALLED", "MDNS_DISCOVERING")),
            "the mDNS search ends with a service" to Step("integrations/adb/AdbMdns.kt", listOf("MDNS_ACCEPTED", "MDNS_DROPPED", "MDNS_DROPPED_NO_ADDRESS")),
            "the mDNS search ends with nothing" to Step("integrations/adb/AdbMdns.kt", listOf("MDNS_NOTHING_ACCEPTED", "MDNS_NOTHING_ACCEPTED_REPEATS")),
            "the pairing starts" to Step("integrations/adb/AdbPairingService.kt", listOf("PAIR_ACTION_START", "PAIR_DISCOVERY_STARTED")),
            "the pairing code is entered" to Step("integrations/adb/AdbPairingService.kt", listOf("PAIR_CODE_SUBMITTED")),
            "the pairing succeeds" to Step("integrations/adb/AdbPairingService.kt", listOf("PAIR_SUCCEEDED")),
            "the pairing fails" to Step("integrations/adb/AdbPairingService.kt", listOf("PAIR_FAILED", "PAIR_FAILED_WRONG_CODE")),
            "a connect attempt is made" to Step("integrations/adb/AdbShell.kt", listOf("WD_TRYING_HOST", "OPEN_PORT_CONNECTED", "LOOPBACK_CONNECTED")),
            "a connect attempt ends without a handshake" to Step("integrations/adb/AdbShell.kt", listOf("CONNECT_NO_HANDSHAKE", "CONNECT_UNAVAILABLE")),
            "the connect port search is told" to Step(
                "integrations/adb/ConnectPortFinder.kt",
                listOf("CP_SEARCHING", "CP_SEARCHING_RESUMING", "CP_SEARCHING_FROM_LAST_GOOD", "CP_NO_PORT", "CP_CONNECT_PORT"),
            ),
            "a grant succeeds" to Step("integrations/adb/AdbShell.kt", listOf("GRANTED", "HEAL_OK")),
            "a grant is refused or does not land" to Step("integrations/adb/AdbShell.kt", listOf("GRANT_BLOCKED", "GRANT_SAID_NOTHING", "GRANT_FAILED", "HEAL_FAILED")),
            "the Wireless debugging screen is opened" to Step("system/SystemIntentHelpers.kt", listOf("OPEN_WD_LAUNCHED", "OPEN_WD_FAILED")),
            "the boot service connects" to Step("services/boot/AdbConnectionService.kt", listOf("BOOT_SVC_CONNECTED")),
            "the boot broadcast completes" to Step("services/boot/BootReceiver.kt", listOf("BOOT_RECV_COMPLETED")),
        )

        /** The trace and decision lines of AdbShell are written through SetupLog with the typed line they were given. */
        val TRACE_AND_DECISION = listOf("AdbShell.kt")

        /**
         * Steps whose files SJ2 moves: until SJ2 moves them the file still holds "not moved yet (SJ2)" rows in the setup debug-only list; once it
         * has none, the file must write through SetupLog.
         */
        val SJ2_STEPS: Map<String, String> = linkedMapOf(
            "a launch attempt and its outcome" to "server/RecorderServerLauncher.kt",
            "the mode change" to "server/RecorderBackend.kt",
            "connected" to "server/RecorderBackend.kt",
        )
    }

    /** The argument text of every `SetupLog.[vdiwe](...)` call in [src], and of AdbMdns's private `note(...)` helper, which writes through SetupLog. */
    fun setupLogCalls(src: String): List<String> {
        val cl = GuardKit.clean(src)
        val out = ArrayList<String>()
        for (m in Regex("""\b(?:SetupLog\s*\.\s*[vdiwe]|note)\s*\(""").findAll(cl.masked)) {
            val open = m.range.last
            val close = GuardKit.matching(cl.masked, open)
            if (close > open) out += cl.code.substring(open + 1, close)
        }
        return out
    }

    /** The (step: template) pairs that no `SetupLog` call of the step's own file names; [callsOf] gives a file's calls. */
    fun uncovered(steps: Map<String, Step>, callsOf: (String) -> List<String>): List<String> =
        steps.flatMap { (name, step) ->
            val calls = callsOf(step.file)
            step.templates.filter { t -> calls.none { Regex("""\b$t\b""").containsMatchIn(it) } }.map { "$name: $it" }
        }

    private fun callsOf(file: String): List<String> =
        setupLogCalls(GuardKit.mainSources().firstOrNull { it.first == file }?.second ?: error("step file $file is not a main source"))

    @Test
    fun everyFirstRunStepIsWrittenThroughSetupLog() {
        val missing = uncovered(Steps.STEPS, ::callsOf)
        assertEquals("first-run step templates their own file never writes through SetupLog (BabApps #484 SJ1 coverage): $missing", emptyList<String>(), missing)
    }

    @Test
    fun theSetupScreenLineIsBuiltAsTheSnapshotTemplateAndWrittenThroughSetupLog() {
        // The line is built by SetupSnapshot.format and handed to SetupLog by `record`, so the template name is not inside the call itself.
        val src = GuardKit.mainSources().first { it.first == "utils/SetupSnapshot.kt" }.second
        assertTrue(src, Regex("""SetupLog\.i\(\s*SetupTag\.SETUP_SCREEN\s*,\s*format\(""").containsMatchIn(src))
        assertTrue(src, Regex("""\.of\(\s*SetupLines\.SNAPSHOT\b""").containsMatchIn(src))
    }

    @Test
    fun theTraceAndDecisionLinesAreWrittenThroughSetupLog() {
        val src = GuardKit.mainSources().first { it.first == "integrations/adb/AdbShell.kt" }.second
        val calls = setupLogCalls(src)
        // `decision` and `trace` hand their typed line to SetupLog with the ADB shell tag, and nothing else writes it a second time.
        assertTrue(calls.toString(), calls.count { Regex("""SetupTag\.ADB_SHELL\s*,\s*text\s*$""").containsMatchIn(it.trim()) } >= 2)
    }

    @Test
    fun theStepsOfSj2StillSitInTheDebugOnlyListUntilSj2MovesThem() {
        val rows = File(GuardKit.moduleDir, "src/test/resources/guard-sites/SetupDebugOnly.tsv").readLines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split('\t') }
        // SJ2's files hold the sites, and their rows say so.
        val sj2 = rows.filter { it.size >= 4 && it[3] == "not moved yet (SJ2)" }
        val sources = GuardKit.mainSources().toMap()
        for ((step, file) in Steps.SJ2_STEPS) {
            val covered = setupLogCalls(sources.getValue(file)).isNotEmpty()
            val pending = sj2.any { it[0] == file }
            assertTrue("the step '$step' is neither written by SetupLog nor a not-yet-moved SJ2 row of $file: SJ2 moves it, then it joins Steps.STEPS", covered || pending)
        }
    }

    @Test
    fun theScannerSeesACallAndTripsOnAMissingStep() {
        val src = "fun f() { SetupLog.i(SetupTag.ADB_PAIRING, typed(SetupLines.PAIR_SUCCEEDED, Arg.port(p))) }\nfun g() { AppLogger.i(TAG, \"x\") }"
        val calls = setupLogCalls(src)
        assertEquals(1, calls.size)
        val here = { _: String -> calls }
        assertEquals(emptyList<String>(), uncovered(mapOf("ok" to Step("f.kt", listOf("PAIR_SUCCEEDED"))), here))
        // Every template of a step is required, and a template written in ANOTHER file does not cover it.
        assertEquals(listOf("two: PAIR_FAILED"), uncovered(mapOf("two" to Step("f.kt", listOf("PAIR_SUCCEEDED", "PAIR_FAILED"))), here))
        assertEquals(listOf("other: PAIR_SUCCEEDED"), uncovered(mapOf("other" to Step("g.kt", listOf("PAIR_SUCCEEDED"))) ) { if (it == "f.kt") calls else emptyList() })
        // A name inside a comment or a string never counts.
        val commented = setupLogCalls("fun f() { SetupLog.i(T, x) /* PAIR_SUCCEEDED */ }")
        assertEquals(listOf("ok: PAIR_SUCCEEDED"), uncovered(mapOf("ok" to Step("f.kt", listOf("PAIR_SUCCEEDED")))) { commented })
    }
}
