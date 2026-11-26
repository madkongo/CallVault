package com.baba.callvault.services.recording.handoff

import com.baba.callvault.services.recording.handoff.AudioHandoffNative.DrainExit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * BabApps #432 (N2-031): the Kotlin [DrainExit] codes are read from the `#define DRAIN_EXIT_*` lines of audiohandoff.cpp, so a
 * code added on one side only fails here instead of mislabelling the one line that says whether a recording is whole.
 */
class DrainExitSyncTest {

    private fun nativeSource(): String {
        val f = listOf(File("src/main/cpp/audiohandoff.cpp"), File("app/src/main/cpp/audiohandoff.cpp")).first { it.isFile }
        return f.readText()
    }

    @Test
    fun `every native DRAIN_EXIT define has the same code in Kotlin, and every Kotlin code has a define`() {
        val defines = Regex("""#define\s+DRAIN_EXIT_(\w+)\s+(\d+)""").findAll(nativeSource())
            .associate { it.groupValues[1] to it.groupValues[2].toInt() }
        assertTrue("found the defines", defines.size >= 7)
        val kotlin = DrainExit.entries.filter { it != DrainExit.UNKNOWN }.associate { it.name to it.code }
        assertEquals(defines, kotlin)
    }

    @Test
    fun `the stage cap exit is not a clean end`() {
        assertTrue(!DrainExit.STAGE_FULL.isClean)
        assertEquals(6, DrainExit.STAGE_FULL.code)
    }
}
