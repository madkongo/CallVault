package com.baba.callvault.server

import com.baba.callvault.R
import com.baba.callvault.services.recording.NoticeCause
import com.baba.callvault.system.storage.MinDurationPolicy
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
            val kept = value("voip_mic_short_saved")
            assertTrue(dir.name, kept.startsWith(normal) && kept != short && kept != normal)
            assertTrue(dir.name, normal.contains("Android") && short.startsWith(normal) && short != normal)
        }
        assertTrue(text.contains("No audio was saved.</string>"))
    }

    @Test fun M3_encodedLengthNotCallLength() {
        assertEquals(R.string.voip_mic_no_audio, MicYield.noticeFor(evidence, 0L))
        assertNotNull(NoticeCause.of(R.string.voip_mic_no_audio))
        assertEquals(R.string.voip_mic_sharing_ignored_warning, MicYield.noticeFor(evidence, 1000L))
        assertEquals(R.string.voip_mic_sharing_ignored_warning, MicYield.noticeFor(evidence, null))
    }

    @Test fun R2D_onlyRetainedSubsecondAudioSaysSaved() {
        for (ms in listOf(1L, 400L, 999L)) {
            for (minimum in listOf(0, 1)) {
                val saved = !MinDurationPolicy.shouldDiscard(ms, minimum, frozen = false)
                val expected = if (minimum == 0) R.string.voip_mic_short_saved else R.string.voip_mic_sharing_ignored_warning
                assertEquals(expected, MicYield.noticeFor(evidence, ms, saved))
            }
        }
        assertEquals(R.string.voip_mic_sharing_ignored_warning, MicYield.noticeFor(evidence, 1000L, true))
        assertEquals(R.string.voip_mic_sharing_ignored_warning, MicYield.noticeFor(evidence, null, true))
        assertNotNull(NoticeCause.of(R.string.voip_mic_short_saved))
    }

    @Test fun R2E_savedCopyDescribesShortClip() {
        val text = File("src/main/res/values/strings.xml").readText()
        assertTrue(text.contains("Less than a second of audio was saved.</string>"))
    }
}
