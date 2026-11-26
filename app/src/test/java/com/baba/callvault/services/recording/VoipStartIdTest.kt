package com.baba.callvault.services.recording

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** BabApps #432 round 2b (B1-2 for app calls): the app-call start learns its own finish id and the end matches it. */
class VoipStartIdTest {
    private val src = listOf(File("src/main/java/com/baba/callvault/services/recording/VoipRecordingCoordinator.kt"), File("app/src/main/java/com/baba/callvault/services/recording/VoipRecordingCoordinator.kt")).first { it.isFile }.readText()

    @Test
    fun `the start reads its id right after startVoipRecording`() {
        // G02-E: the start goes through RecorderStart.voip (the method chosen up front); the id is still read right after it.
        val after = src.substringAfter("RecorderStart.voip(")
        assertTrue(after.substringBefore("\n    }\n").contains("RecorderFinish.startedId("))
    }

    @Test
    fun `the end matches that id`() {
        assertTrue(src.contains("expectedId = voipStartFinishId"))
    }
}
