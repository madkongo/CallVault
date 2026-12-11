package com.baba.callvault.services.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** R4-5 (BabApps #434 r4): the 3 s windows run from the arrival of the change notification, not from the handler's turn. */
class WdChangeArrivalTest {
    @Test
    fun `the handler is given the time the notification arrived, not the time it runs`() {
        val a = WdChangeArrival()
        a.note(1_000)
        assertEquals(1_000L, a.take(nowElapsedMs = 3_500))
    }

    @Test
    fun `the first arrival of a coalesced burst wins`() {
        val a = WdChangeArrival()
        a.note(1_000)
        a.note(1_800)
        assertEquals(1_000L, a.take(nowElapsedMs = 2_000))
    }

    @Test
    fun `a taken arrival is consumed and a direct call falls back to now`() {
        val a = WdChangeArrival()
        a.note(1_000)
        a.take(nowElapsedMs = 2_000)
        assertEquals(9_000L, a.take(nowElapsedMs = 9_000))
    }

    @Test
    fun `the observer stamps the arrival and the handler takes it`() {
        val src = listOf("src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt",
            "app/src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt")
            .map { java.io.File(it) }.first { it.exists() }.readText()
        assertTrue(src.contains("wdChangeHandler.noteArrival()"))
        assertTrue(src.contains("private fun handleWirelessDebuggingChange() = wdChangeHandler.handle()"))
    }
}
