package com.baba.callvault.utils.safelog

import com.baba.callvault.guards.GuardKit
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G12-B2 F0a r2 (BabApps #484, security L2): ThreadNames is the closed list of our `cv-` thread and bounded-call names, held
 * equal to every `"cv-…"` literal in the main sources (outside utils/safelog), so a new name fails here until it is listed.
 * A leak sample: a Dana thread name prints `<thread>` (ArgFactoriesTest).
 */
class ThreadNamesTest {

    @Test
    fun theListEqualsTheNamesInTheSources() {
        val literal = Regex(""""(cv-[a-z0-9-]+)""")
        val found = GuardKit.mainSources().filter { !it.first.startsWith("utils/safelog/") || it.first.startsWith("utils/safelog/templates/") }
            .flatMap { (_, s) -> literal.findAll(s).map { it.groupValues[1] }.toList() }.toSet()
        val listed = ThreadNames.NAMES + ThreadNames.COUNTED + ThreadNames.REPAIR
        assertEquals("[] | []", "${(found - listed).sorted()} | ${(listed - found).sorted()}")
    }
}
