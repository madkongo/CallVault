package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #576: a worker that goes foreground and then returns at once makes WorkManager start its foreground service and stop it
 * again within milliseconds; about one run in a hundred the stop beats `startForeground` and Android kills the app with
 * ForegroundServiceDidNotStartInTimeException. A run that retries every second turns that into a crash loop. So every quick
 * early exit of a worker that goes foreground (a mode, a held run, a missing model, nothing to do) comes BEFORE the call.
 *
 * Three parts: the workers whose order is checked (the call must come after the named early exits); no `setForeground(` or
 * `setForegroundAsync(` outside [com.baba.callvault.utils.ForegroundPromotion], which holds a worker's return until the foreground
 * start has settled; and every worker that promotes runs its whole doWork inside `promotion.settling`.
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
                    "TranscriptionEngineChoice.WaitForModel ->",
                    "TranscriptionEngineChoice.CloudNotSetUp ->",
                    "UnattendedRunPolicy.mustWaitForUnmetered(",
                    "names.isEmpty()",
                ),
            ),
            Rule("summary/SummaryWorker.kt", PROMOTION_PROMOTE, listOf("preflight(queued")),
        )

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
