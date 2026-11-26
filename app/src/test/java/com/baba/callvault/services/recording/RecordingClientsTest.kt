package com.baba.callvault.services.recording

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #410 (G8): which OTHER apps were recording during a call that came out silent. Fixtures are in the real
 * `RecordActivityMonitor` format (dumpsys audio, "MM-dd HH:mm:ss:SSS rec start riid uid session src ... pack:").
 */
class RecordingClientsTest {

    private val utc: ZoneId = ZoneOffset.UTC
    private val own = "com.baba.callvault"

    private fun at(month: Int, day: Int, h: Int, m: Int, s: Int): Long =
        LocalDateTime.of(2026, month, day, h, m, s).toInstant(ZoneOffset.UTC).toEpochMilli()

    private fun packs(dump: String?, from: Long = at(11, 24, 13, 0, 0), to: Long = at(11, 24, 13, 5, 0)) =
        RecordingClients.concurrentPackages(dump, own, from, to, utc)

    @Test
    fun `a call-screening app that started recording during the call is named`() {
        val dump = """
            11-24 13:00:02:100 rec start riid:101 uid:10188 session:1234 src:VOICE_CALL not silenced pack:com.google.android.dialer
            11-24 13:00:03:000 rec start riid:102 uid:2000 session:1235 src:VOICE_CALL not silenced pack:com.android.shell
        """.trimIndent()
        assertEquals(listOf("com.google.android.dialer"), packs(dump))
    }

    @Test
    fun `the shell recorder host and CallVault itself are never named`() {
        val dump = """
            11-24 13:00:03:000 rec start riid:102 uid:2000 session:1235 src:VOICE_CALL not silenced pack:com.android.shell
            11-24 13:00:04:000 rec start riid:103 uid:10555 session:1236 src:MIC not silenced pack:com.baba.callvault
            11-24 13:00:05:000 rec start riid:104 uid:1041 session:1237 src:HOTWORD not silenced pack:android
        """.trimIndent()
        assertEquals(emptyList<String>(), packs(dump))
    }

    @Test
    fun `an app that stopped before the call started is not named`() {
        val dump = """
            11-24 12:10:00:000 rec start riid:201 uid:10300 session:2000 src:MIC not silenced pack:com.example.voicememo
            11-24 12:10:30:000 rec stop riid:201 uid:10300 session:2000 src:MIC not silenced pack:com.example.voicememo
        """.trimIndent()
        assertEquals(emptyList<String>(), packs(dump))
    }

    @Test
    fun `an app that recorded inside the call window and stopped before the dump is named`() {
        val dump = """
            11-24 13:01:00:000 rec start riid:301 uid:10300 session:3000 src:VOICE_COMMUNICATION not silenced pack:com.whatsapp
            11-24 13:03:00:000 rec stop riid:301 uid:10300 session:3000 src:VOICE_COMMUNICATION not silenced pack:com.whatsapp
        """.trimIndent()
        assertEquals(listOf("com.whatsapp"), packs(dump))
    }

    @Test
    fun `a hotword listener is never named, however long it has been live`() {
        val dump = "11-24 09:00:00:000 rec start riid:401 uid:10201 session:4000 src:HOTWORD not silenced pack:com.google.android.googlequicksearchbox"
        assertEquals(emptyList<String>(), packs(dump))
    }

    @Test
    fun `voice recognition counts only when it started inside the call`() {
        val before = "11-24 09:00:00:000 rec start riid:1 uid:10201 session:1 src:VOICE_RECOGNITION not silenced pack:com.a.assistant"
        val inside = "11-24 13:01:00:000 rec start riid:2 uid:10202 session:2 src:VOICE_RECOGNITION not silenced pack:com.b.assistant"
        assertEquals(emptyList<String>(), packs(before))
        assertEquals(listOf("com.b.assistant"), packs(inside))
    }

    @Test
    fun `a live client holding a call source from before the call is named, one on the plain mic is not`() {
        val callSource = "11-24 12:59:00:000 rec start riid:1 uid:10201 session:1 src:VOICE_CALL not silenced pack:com.a.screening"
        val plainMic = "11-24 12:59:00:000 rec start riid:2 uid:10202 session:2 src:MIC not silenced pack:com.b.recorder"
        assertEquals(listOf("com.a.screening"), packs(callSource))
        assertEquals(emptyList<String>(), packs(plainMic))
    }

    @Test
    fun `at most five names are given`() {
        val dump = (1..8).joinToString("\n") {
            "11-24 13:01:0$it:000 rec start riid:$it uid:1030$it session:$it src:MIC not silenced pack:com.app$it"
        }
        assertEquals(5, packs(dump).size)
    }

    @Test
    fun `names are distinct and sorted`() {
        val dump = """
            11-24 13:01:00:000 rec start riid:1 uid:10300 session:1 src:MIC not silenced pack:com.b.app
            11-24 13:01:01:000 rec update riid:1 uid:10300 session:1 src:MIC silenced pack:com.b.app
            11-24 13:01:02:000 rec start riid:2 uid:10301 session:2 src:MIC not silenced pack:com.a.app
        """.trimIndent()
        assertEquals(listOf("com.a.app", "com.b.app"), packs(dump))
    }

    @Test
    fun `nothing readable names nobody`() {
        assertEquals(emptyList<String>(), packs(null))
        assertEquals(emptyList<String>(), packs(""))
        assertEquals(emptyList<String>(), packs("Can't find service: audio"))
    }

    @Test
    fun `the real OnePlus capture names the WhatsApp call that overlapped, and only it`() {
        val text = checkNotNull(javaClass.classLoader?.getResourceAsStream("dumpsys_audio_submix_orphans.txt")).bufferedReader().readText()
        val found = RecordingClients.concurrentPackages(text, own, at(9, 2, 18, 44, 25).let { it }, at(9, 2, 18, 45, 40), utc)
        assertTrue(found.toString(), found == listOf("com.whatsapp"))
    }
}
