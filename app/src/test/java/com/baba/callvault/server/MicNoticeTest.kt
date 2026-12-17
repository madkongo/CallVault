package com.baba.callvault.server

import com.baba.callvault.R
import com.baba.callvault.services.recording.NoticeCause
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class MicNoticeTest {
    private val evidence = "MIC_CONTENTION: QUIRK (src=MIC) action=yielded"

    @Test fun M2_neutralInEveryLocale() {
        val res = File("src/main/res")
        val text = res.resolve("values/strings.xml").readText()
        assertTrue(text.contains("Android reported the call app’s microphone as silenced, so recording stopped to protect your call.</string>"))
        for (dir in res.listFiles().orEmpty().filter { it.name.startsWith("values") }) {
            val strings = dir.resolve("strings.xml").readText()
            fun value(key: String) = Regex("""name="$key">([^<]+)</string>""").find(strings)!!.groupValues[1]
            val normal = value("voip_mic_sharing_ignored_warning")
            val short = value("voip_mic_no_audio")
            assertTrue(dir.name, normal.contains("Android") && short.startsWith(normal) && short != normal)
        }
        assertTrue(text.contains("No audio was saved.</string>"))
    }

    @Test fun M3_encodedLengthNotCallLength() {
        for (ms in listOf(0L, 400L, 999L)) assertEquals(R.string.voip_mic_no_audio, MicYield.noticeFor(evidence, ms))
        assertNotNull(NoticeCause.of(R.string.voip_mic_no_audio))
        assertEquals(R.string.voip_mic_sharing_ignored_warning, MicYield.noticeFor(evidence, 1000L))
        assertEquals(R.string.voip_mic_sharing_ignored_warning, MicYield.noticeFor(evidence, null))
    }
}
