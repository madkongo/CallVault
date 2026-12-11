package com.baba.callvault.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The phone rule was rewritten on 2026-11-26 so Android's ICU engine can compile it (its look-behinds nested look-arounds,
 * and one held a `*`, so LogRedaction failed to load and the app crashed at startup). The rewrite must redact exactly
 * what the old rule redacted. This runs the OLD rule, kept here verbatim, and [LogRedaction.redact] over a large
 * generated set of lines built from the keys, values and separators the rule cares about, and requires the same output.
 *
 * Only lines the phone rule alone decides are used: no recording-name extension, no `@`, no `sk`, so the name, e-mail and
 * API-key rules leave them alone and the output is the phone rule's.
 */
class LogRedactionLookBehindRewriteTest {

    @Test
    fun rewrittenPhoneRuleRedactsExactlyWhatTheOldRuleDid() {
        val random = Random(SEED)
        var compared = 0
        var redactedSomething = 0
        var exemptedSomething = 0
        val mismatches = mutableListOf<String>()
        repeat(LINES) {
            val line = buildString { repeat(random.nextInt(1, MAX_TOKENS + 1)) { append(TOKENS[random.nextInt(TOKENS.size)]) } }
            if (!phoneRuleAlone(line)) return@repeat
            compared++
            val expected = OLD_PHONE_REGEX.replace(line, PLACEHOLDER)
            val actual = LogRedaction.redact(line, SALT)
            if (expected != actual && mismatches.size < 20) mismatches += "in:  ${line.debug()}\nold: ${expected.debug()}\nnew: ${actual.debug()}"
            if (expected != line) redactedSomething++
            if (expected == line && BARE_PHONE.containsMatchIn(line)) exemptedSomething++
        }
        assertTrue("too few lines compared: $compared", compared > LINES / 2)
        assertTrue("the corpus never hits the rule: $redactedSomething", redactedSomething > 1_000)
        assertTrue("the corpus never hits an exemption: $exemptedSomething", exemptedSomething > 1_000)
        assertEquals(mismatches.joinToString("\n\n"), 0, mismatches.size)
    }

    @Test
    fun handPickedKeyCasesMatchTheOldRule() {
        listOf(
            "size=1234567", "Size=1234567", "fileSize=1234567", "file_size=1234567", "discount=1234567", "xsize=1234567",
            "uptime=1234567890", "uptime=0541234567", "uptime=541-234-5678", "ppid=4242424", "xppid=4242424", "Ppid=4242424",
            "procPpid=4242424", "startedAt=1700000000000", "startedAt=17000000000000", "At=1700000000000", "_At=1700000000000",
            "size: 1234567", "size= +1234567", "size=+1234567", "tail0=1234567", "gap0=1234567 ", "uptime=1234567.5",
            "uptime=1234567 8", "ms=1234567", "1234567 ms", "ppid=12345678ms", "\nsize=1234567", "éuptime=12345678",
            "pid 1234567", "(pid 1234567)", "pid 0541234567", "pid  1234567", "pid\t1234567", "rapid 1234567", "_pid 1234567",
        ).forEach { line -> assertEquals(line, OLD_PHONE_REGEX.replace(line, PLACEHOLDER), LogRedaction.redact(line, SALT)) }
    }

    private fun phoneRuleAlone(line: String) =
        !line.contains('@') && !line.contains("sk") && !line.contains("bearer", ignoreCase = true) &&
            !LogRedaction.mayContainRecordingName(line)

    private fun String.debug() = replace("\n", "\\n")

    private companion object {
        const val SEED = 20261126
        const val LINES = 200_000
        const val MAX_TOKENS = 12
        const val SALT = "rewrite-test-salt"
        const val PLACEHOLDER = "[PHONE_REDACTED]"
        val BARE_PHONE = Regex("""\d{7}""")

        val TOKENS = listOf(
            "size", "Size", "ms", "Ms", "millis", "bytes", "Bytes", "pid", "Pid", "ppid", "Ppid", "uptime", "Uptime", "UPTIME",
            "tail0", "gap0", "At", "startedAt", "count", "Count", "account", "x", "a", "Z", "_", "=", ":", " ", "  ", "\t", "+",
            "-", ".", "(", ")", "\n", "é", "0", "1", "5", "9", "054", "12", "123", "1234", "1234567", "0541234567",
            "1700000000000", "17000000000000", "541-234-5678", "+972 54-123-4567", "(054)1234567", "frames", "Hz", "B", "s",
            "file", "Duration", "delay", "timeout",
        )

        // The rule as it stood before the rewrite (LogRedaction.kt at b10a5cb35), resolved. Do not edit: it is the reference.
        private const val OLD_MEASUREMENT_KEYS =
            "(?:(?:(?<![A-Za-z0-9])|(?<=_))(?i:ms|millis|bytes|size|elapsed|pid|uid|version|length|duration|delay|timeout|count|frames|samples)" +
                "|(?<=[a-z0-9])(?:Ms|Millis|Bytes|Size|Elapsed|Pid|Uid|Version|Length|Duration|Delay|Timeout|Count|Frames|Samples))"
        private const val OLD_WHOLE_NUMBER_KEYS =
            "(?:(?:(?<![A-Za-z0-9])|(?<=_))(?i:ppid|uptime|tail0|gap0)|(?<=[a-z0-9])(?:Ppid|Uptime))"
        private const val OLD_WHOLE_NUMBER_VALUE = "(?=[1-9][0-9]*(?![-.\\s]?[0-9]))"
        private const val OLD_EPOCH_MS_KEY = "(?<=[a-z0-9])At"
        private const val OLD_EPOCH_MS_VALUE = "(?=[0-9]{13}(?![0-9]))"
        private const val OLD_MEASUREMENT_UNITS = "frames|samples|bytes|ms|Hz|kHz|KB|MB|GB"

        val OLD_PHONE_REGEX = Regex(
            "(?<!\\d)" +
                "(?<!(?:$OLD_MEASUREMENT_KEYS)[=:]\\s?)" +
                "(?<!(?:$OLD_WHOLE_NUMBER_KEYS)[=:]\\s?$OLD_WHOLE_NUMBER_VALUE)" +
                "(?<!$OLD_EPOCH_MS_KEY[=:]\\s?$OLD_EPOCH_MS_VALUE)" +
                // F-end (BabApps #484), a deliberate addition to the reference, not part of the rewrite: a whole number after the word pid and ONE space.
                "(?<!(?:(?<![A-Za-z0-9])|(?<=_))(?i:pid) $OLD_WHOLE_NUMBER_VALUE)" +
                // The digit groups follow G12-B0's widened separators ([-.\\s/_]{0,3}, the (0) trunk): this test pins the
                // look-behind REWRITE, so only the look-behinds above are the old text.
                "(?:\\+?\\d{1,3}[-.\\s/_]{0,3}(?:\\(0\\)[-.\\s/_]{0,3})?)?" +
                "(?:\\(\\d{1,4}\\)|\\d{1,4})" +
                "[-.\\s/_]{0,3}\\d{3,4}" +
                "[-.\\s/_]{0,3}\\d{3,4}" +
                "(?!\\d)" +
                "(?!\\s*(?:$OLD_MEASUREMENT_UNITS)\\b)" +
                "(?![sB]\\b)"
        )
    }
}
