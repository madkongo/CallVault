package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #576: a worker that goes foreground and then ends at once makes WorkManager start its foreground service and stop it
 * again; a loop of such runs queues a new START behind a STOP, and Android kills the app with ForegroundServiceDidNotStartInTime
 * Exception (the mechanism is in the KDoc of [com.baba.callvault.utils.ForegroundPromotion]). So every quick early exit of a worker
 * that goes foreground (a mode, a held run, a missing model, nothing to do) comes BEFORE the call.
 *
 * Parts: the workers whose order is checked (the call must come after the named early exits; for the transcription worker the CALL
 * of `lastingPreconditionExit`, not the text of a `when` branch); no `setForeground(` or `setForegroundAsync(` outside
 * [com.baba.callvault.utils.ForegroundPromotion]; every worker that promotes runs its whole doWork inside `promotion.settling`; and
 * the call-end check builds no engine.
 */
class ForegroundAfterEarlyExitsGuardTest {

    private data class Rule(val file: String, val call: Regex, val after: List<String>)

    private companion object {
        /** `promote()` is the transcription worker's wrapper around setForeground; its own definition is not a call. */
        val PROMOTE_CALL = Regex("""(?<!fun )(?<![\w.])promote\(\)""")
        val SET_FOREGROUND = Regex("""(?<![\w])set(?:Foreground|ForegroundAsync)\(""")
        val PROMOTION_PROMOTE = Regex("""\bpromotion\.promote\(""")
        const val HELPER = "utils/ForegroundPromotion.kt"

        val RULES = listOf(
            Rule(
                "transcription/TranscriptionWorker.kt", PROMOTE_CALL,
                listOf(
                    // The CALL of the exit that holds a run for a missing model, a cloud engine not set up or a metered network (the
                    // `when` text of its branches is not a call, and sits in the function's own body).
                    "lastingPreconditionExit(early",
                    "TranscriptionRunGate.tryEnter(",
                    "names.isEmpty()",
                ),
            ),
            Rule("summary/SummaryWorker.kt", PROMOTION_PROMOTE, listOf("preflight(queued")),
        )

        val EXIT_CALL = Regex("""(?<!fun )(?<![\w.])lastingPreconditionExit\(""")

        /** Problems of the order "an exit call first, every promote call after it" in one source. */
        fun exitBeforePromoteProblems(masked: String): List<String> {
            val firstExit = EXIT_CALL.find(masked)?.range?.first ?: return listOf("no call of lastingPreconditionExit")
            return PROMOTE_CALL.findAll(masked).map { it.range.first }.filter { it < firstExit }.map { "promote() at offset $it comes before the first call of lastingPreconditionExit at $firstExit" }.toList()
        }

        fun offsets(masked: String, call: Regex): List<Int> = call.findAll(masked).map { it.range.first }.toList()

        /** Problems of one rule against one source: the call missing, or any listed early exit not strictly before it. */
        fun problems(rule: Rule, src: String): List<String> {
            val cleaned = GuardKit.clean(src)
            val first = offsets(cleaned.masked, rule.call).minOrNull() ?: return listOf("${rule.file}: no foreground call found")
            return rule.after.mapNotNull { marker ->
                val at = cleaned.code.indexOf(marker)
                when {
                    at < 0 -> "${rule.file}: the early exit '$marker' is gone; update the guard with the change"
                    at > first -> "${rule.file}:${cleaned.lineOf(first)}: foreground before the early exit '$marker' (line ${cleaned.lineOf(at)})"
                    else -> null
                }
            }
        }
    }

    @Test
    fun everyForegroundWorkerExitsEarlyBeforeGoingForeground() {
        val sources = GuardKit.mainSources().toMap()
        val found = RULES.flatMap { rule ->
            val src = sources[rule.file] ?: return@flatMap listOf("${rule.file}: file not found")
            problems(rule, src)
        }
        assertTrue("BabApps #576: do every quick early exit before setForeground.\n" + found.joinToString("\n"), found.isEmpty())
    }

    @Test
    fun lastingPreconditionsEndTheRunBeforeTheGateIsTaken() {
        val src = GuardKit.clean(GuardKit.mainSources().toMap().getValue("transcription/TranscriptionWorker.kt")).code
        val exit = src.indexOf("lastingPreconditionExit(early")
        val gate = src.indexOf("TranscriptionRunGate.tryEnter(")
        assertTrue("the lasting-precondition exit is gone", exit > 0 && gate > 0)
        assertTrue("BabApps #576 (A-1): no model / no cloud set-up / metered must end the run before it takes the gate", exit < gate)
    }

    @Test
    fun everyPromoteCallOfTheTranscriptionWorkerFollowsACallOfTheLastingPreconditionExit() {
        val cleaned = GuardKit.clean(GuardKit.mainSources().toMap().getValue("transcription/TranscriptionWorker.kt"))
        val problems = exitBeforePromoteProblems(cleaned.masked)
        assertEquals("BabApps #576: call lastingPreconditionExit before every promote()", emptyList<String>(), problems)
    }

    @Test
    fun anExitDefinedButCalledAfterPromoteTrips() {
        val late = "suspend fun promote() { setForeground(x) }\n" +
            "fun lastingPreconditionExit() { when (c) { WaitForModel -> return } }\n" +
            "fun run() {\n  promote()\n  lastingPreconditionExit()\n}\n"
        val early = "suspend fun promote() { setForeground(x) }\n" +
            "fun lastingPreconditionExit() { when (c) { WaitForModel -> return } }\n" +
            "fun run() {\n  lastingPreconditionExit()\n  promote()\n}\n"
        assertEquals(1, exitBeforePromoteProblems(GuardKit.clean(late).masked).size)
        assertEquals(emptyList<String>(), exitBeforePromoteProblems(GuardKit.clean(early).masked))
    }

    @Test
    fun theCallEndCheckBuildsNoEngineAndDecryptsNoKey() {
        val src = GuardKit.clean(GuardKit.mainSources().toMap().getValue("transcription/TranscriptionScheduler.kt")).masked
        val start = src.indexOf("val realNothingCanTranscribe")
        assertTrue("realNothingCanTranscribe is gone; update the guard with the change", start > 0)
        val body = src.substring(start, src.indexOf("internal var nothingCanTranscribe", start))
        val banned = listOf("choose(", "CloudKeyStore", "CloudTranscriber", "CloudTranscriptionClient").filter { it in body }
        assertEquals("BabApps #576: the call-end check runs on every call: no engine, no key decrypt, no client", emptyList<String>(), banned)
    }

    @Test
    fun noTranscriptionBackOffIsLinear() {
        val linear = Regex("""BackoffPolicy\.LINEAR""")
        val hits = GuardKit.mainSources()
            .filter { (path, src) -> (path.startsWith("transcription/") || path.startsWith("summary/")) && linear.containsMatchIn(GuardKit.clean(src).masked) }
            .map { it.first }
        assertEquals("BabApps #576 (A-2): a transcription or summary back-off is EXPONENTIAL (capped at 5 h by WorkManager)", emptyList<String>(), hits)
    }

    @Test
    fun setForegroundIsCalledOnlyByTheHelper() {
        val callers = GuardKit.mainSources()
            .filter { (path, src) -> path != HELPER && offsets(GuardKit.clean(src).masked, SET_FOREGROUND).isNotEmpty() }
            .map { it.first }
        assertEquals("BabApps #576: go foreground only through ForegroundPromotion.promote, which settles the start", emptyList<String>(), callers)
    }

    @Test
    fun everyWorkerThatPromotesRunsItsWholeDoWorkInsideSettling() {
        val users = GuardKit.mainSources().filter { (path, src) -> path != HELPER && "ForegroundPromotion(" in GuardKit.clean(src).masked }
        assertTrue("the scan found no foreground worker", users.size >= 6)
        val missing = users.filter { (_, src) ->
            !Regex("""override suspend fun doWork\(\)[^=\n]*=\s*promotion\.settling\s*\{""").containsMatchIn(GuardKit.clean(src).masked)
        }.map { it.first }
        assertEquals("doWork must be `= promotion.settling { ... }` so the return waits for startForeground", emptyList<String>(), missing)
    }

    @Test
    fun aDoWorkOutsideSettlingTrips() {
        val bad = "class W { private val promotion = ForegroundPromotion(this)\n override suspend fun doWork(): Result { return x } }"
        val ok = "class W { private val promotion = ForegroundPromotion(this)\n override suspend fun doWork(): Result = promotion.settling { run() } }"
        val re = Regex("""override suspend fun doWork\(\)[^=\n]*=\s*promotion\.settling\s*\{""")
        assertTrue(!re.containsMatchIn(GuardKit.clean(bad).masked))
        assertTrue(re.containsMatchIn(GuardKit.clean(ok).masked))
        assertTrue(SET_FOREGROUND.containsMatchIn("worker.setForegroundAsync(info)"))
    }

    @Test
    fun aForegroundCallBeforeAnEarlyExitTrips() {
        val rule = Rule("sample.kt", PROMOTE_CALL, listOf("WaitForModel ->"))
        val sample = "suspend fun promote() { setForeground(x) }\nfun run() {\n  promote()\n  when (c) {\n    WaitForModel -> return\n  }\n}\n"
        val problems = problems(rule, sample)
        assertEquals(problems.toString(), 1, problems.size)
        assertTrue(problems.single(), "foreground before the early exit" in problems.single())
    }

    @Test
    fun aForegroundCallAfterTheEarlyExitsPasses() {
        val rule = Rule("sample.kt", PROMOTE_CALL, listOf("WaitForModel ->"))
        val ok = "suspend fun promote() { setForeground(x) }\nfun run() {\n  when (c) {\n    WaitForModel -> return\n  }\n  promote()\n}\n"
        assertEquals(emptyList<String>(), problems(rule, ok))
    }
}
