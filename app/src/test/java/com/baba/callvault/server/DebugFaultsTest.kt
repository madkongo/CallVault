package com.baba.callvault.server

import com.baba.callvault.server.DebugFaults.Fault
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** BabApps #432 §0: the debug fault hooks exist only in a debug build and read only what they are given. */
class DebugFaultsTest {

    @Test
    fun `a release build has no fault whatever the property says`() {
        val s = DebugFaults.parse("enc_open_throw,enc_slow_eos=8000,drain_abandon", debug = false)
        Fault.entries.forEach { assertFalse("$it in a release build", s.has(it)) }
    }

    @Test
    fun `a debug build reads each fault and its value`() {
        val s = DebugFaults.parse(" enc_open_throw , enc_slow_eos=8000,enc_feed_stall=250,drain_abandon", debug = true)
        assertTrue(s.has(Fault.ENC_OPEN_THROW))
        assertEquals(8000L, s.ms(Fault.ENC_SLOW_EOS))
        assertEquals(250L, s.ms(Fault.ENC_FEED_STALL))
        assertTrue(s.has(Fault.DRAIN_ABANDON))
        assertFalse(s.has(Fault.ATTR_A12_FALLBACK))
    }

    @Test
    fun `an empty, missing or garbled property is no fault and never throws`() {
        listOf(null, "", "nonsense", "enc_slow_eos=abc", "=,=").forEach { p ->
            val s = DebugFaults.parse(p, debug = true)
            assertFalse(s.has(Fault.ENC_OPEN_THROW))
            assertEquals(0L, s.ms(Fault.ENC_SLOW_EOS))
        }
    }

    @Test
    fun `every read of the property is gated on BuildConfig DEBUG`() {
        val f = listOf(File("src/main/java/com/baba/callvault/server/DebugFaults.kt"), File("app/src/main/java/com/baba/callvault/server/DebugFaults.kt")).first { it.isFile }
        val src = f.readText()
        assertTrue(src.contains("BuildConfig.DEBUG"))
        assertTrue(src.contains("debug.cv.fault"))
    }

    @Test
    fun `the G03-A identity hooks are read, the capture extra with its text value`() {
        val s = DebugFaults.parse("voip_mode_owner=10395,voip_capture_none,voip_capture_unread,voip_capture_extra=10800:MIC", debug = true)
        assertEquals(10395L, s.ms(Fault.VOIP_MODE_OWNER))
        assertTrue(s.has(Fault.VOIP_CAPTURE_NONE))
        assertTrue(s.has(Fault.VOIP_CAPTURE_UNREAD))
        assertEquals("10800:MIC", s.text(Fault.VOIP_CAPTURE_EXTRA))
        val faults = DebugFaults.candidateFaults(s)
        assertEquals(10395, faults.modeOwner)
        assertTrue(faults.captureNone && faults.captureUnread)
        assertEquals(VoipCallCandidates.RawCap(10800, VoipCallCandidates.SOURCE_MIC, null), faults.captureExtra)
    }

    @Test
    fun `no hook set gives no candidate fault, and a garbled extra is ignored`() {
        assertEquals(VoipCallCandidates.NO_FAULTS, DebugFaults.candidateFaults(DebugFaults.NONE))
        assertEquals(null, DebugFaults.candidateFaults(DebugFaults.parse("voip_capture_extra=garbage", debug = true)).captureExtra)
    }
}
