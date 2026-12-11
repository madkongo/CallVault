package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.File

/**
 * G12-B2 guards (BabApps #484, owner decision A, 2026-11-29): the allow rows of a review-class guard, one per site, each with
 * a REASON, in guard-sites/<name>.tsv. A row is `key columns TAB reason`. A ratchet in three parts: a site with no row fails
 * (new), a row with no site fails (stale: the batch that fixed it deletes it), and the row count must EQUAL the guard's
 * ceiling. A batch that deletes rows must lower the constant to match, so the slack can never be refilled with new rows, and
 * test-weakening.py sees every rise of the constant.
 */
object SiteRows {
    class Row(val key: String, val reason: String)

    fun file(name: String) = File(GuardKit.moduleDir, "src/test/resources/guard-sites/$name.tsv")

    /** The rows of [name]: the last column is the reason, the others (joined by TAB) are the key. */
    fun read(name: String): List<Row> = file(name).takeIf { it.isFile }?.readLines().orEmpty()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { line ->
            val cols = line.split('\t')
            require(cols.size >= 2) { "$name.tsv: a row needs a key and a reason, tab-separated: $line" }
            Row(cols.dropLast(1).joinToString("\t"), cols.last().trim())
        }

    /** The problems of [rows] against the sites [found] (key to where it is). Empty means the guard holds. */
    fun problems(name: String, rows: List<Row>, ceiling: Int, found: List<Pair<String, String>>, reasonOk: (String) -> Boolean, reasonShape: String): List<String> {
        val out = mutableListOf<String>()
        if (rows.size != ceiling) out += "$name.tsv holds ${rows.size} rows, the ceiling is $ceiling: they must be equal (rows were deleted: lower the ceiling to ${rows.size}; it never goes up, nothing is added)"
        rows.filter { !reasonOk(it.reason) }.forEach { out += "$name.tsv: the reason of '${it.key}' must be $reasonShape, it is '${it.reason}'" }
        val left = rows.groupingBy { it.key }.eachCount().toMutableMap()
        for ((key, where) in found) {
            val n = left[key] ?: 0
            if (n > 0) left[key] = n - 1 else out += "NEW site, no row in $name.tsv: $where"
        }
        left.filterValues { it > 0 }.keys.sorted().forEach { out += "STALE row in $name.tsv (the site is gone: delete the row): $it" }
        return out
    }

    /** Asserts [problems] is empty, with [advice] in the message. */
    fun check(name: String, ceiling: Int, found: List<Pair<String, String>>, reasonOk: (String) -> Boolean, reasonShape: String, advice: String) {
        val p = problems(name, read(name), ceiling, found, reasonOk, reasonShape)
        assertTrue("$advice\n" + p.joinToString("\n"), p.isEmpty())
    }

    /** The calls of [call] (a regex that ends at the opening paren) in [src]: the normalised call text, and its line. */
    fun calls(src: String, call: Regex): List<Pair<String, Int>> {
        val cl = GuardKit.clean(src)
        return call.findAll(cl.masked).mapNotNull { m ->
            val open = m.range.last
            val close = GuardKit.matching(cl.masked, open).takeIf { it >= 0 } ?: return@mapNotNull null
            cl.code.substring(m.range.first, close + 1).replace(Regex("""\s+"""), " ") to cl.lineOf(m.range.first)
        }.toList()
    }

    fun assertSameList(message: String, expected: List<String>, actual: List<String>) = assertEquals(message, expected, actual)
}
