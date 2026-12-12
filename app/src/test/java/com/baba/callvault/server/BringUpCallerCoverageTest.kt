package com.baba.callvault.server

import com.baba.callvault.guards.GuardKit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #484 A2: the bring-up lines name who asked by a closed [BringUpCaller]. This holds the list to the code: every main file that calls
 * `ensureRunning(` has a class the list knows, so no real caller can read `OTHER`, and every constant names a class that exists.
 */
class BringUpCallerCoverageTest {

    private val decl = Regex("""(?m)^(?:(?:internal|private|public|data|open|abstract|sealed|enum)\s+)*(?:class|object)\s+(\w+)""")

    @Test
    fun `every file that asks for a bring-up has a class the caller list knows`() {
        val callers = GuardKit.mainSources().filter { (path, src) ->
            !path.endsWith("server/RecorderBackend.kt") && Regex("""\bensureRunning\(""").containsMatchIn(src)
        }
        assertTrue("no caller was found, so the scan is broken", callers.size >= 10)
        for ((path, src) in callers) {
            val classes = decl.findAll(src).map { it.groupValues[1] }.toList()
            assertTrue("$path asks for a bring-up and none of ${classes} is in BringUpCaller", classes.any { BringUpCaller.ofClass(it) != BringUpCaller.OTHER })
        }
    }

    @Test
    fun `every constant names a class of ours`() {
        val names = GuardKit.mainSources().flatMap { (_, src) -> decl.findAll(src).map { it.groupValues[1] } }.toSet()
        for (c in BringUpCaller.entries.filter { it.cls.isNotEmpty() }) assertTrue("${c.name} names ${c.cls}", c.cls in names)
    }

    @Test
    fun `a lambda or a companion folds into the class that holds it, and a stranger reads other`() {
        assertEquals(BringUpCaller.CALL_BRING_UP, BringUpCaller.ofClass("com.baba.callvault.server.CallBringUp\$run\$1"))
        assertEquals(BringUpCaller.OTHER, BringUpCaller.ofClass("org.junit.Runner"))
    }
}
