package com.baba.callvault.server

import com.baba.callvault.services.recording.OtherRecorders
import com.baba.callvault.services.recording.RecordingClients
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/**
 * BabApps #545 S2-H6: the "who else is recording" read at 6 s into a carrier call answers from the recorder's own (un-anonymised) live
 * recording list, and runs `dumpsys audio` only when that list cannot settle it. A counter proves the dump bound.
 */
class OtherRecordersLiveTest {

    private val own = "com.baba.callvault"
    private fun cap(uid: Int, source: Int) = VoipCallCandidates.RawCap(uid, source, silenced = false, active = true)
    private val pkgs = mapOf(10188 to arrayOf("com.google.android.dialer"), 10345 to arrayOf(own), 10500 to arrayOf("a.one", "a.two"), 10600 to arrayOf("com.other.mic"))

    private class Run(val text: String?, val dumps: Int)

    private fun seen(caps: List<VoipCallCandidates.RawCap>?) = caps?.map { OtherRecordersLive.Seen(it, pkgs[it.uid]) }

    private fun run(
        caps: List<VoipCallCandidates.RawCap>?,
        dump: String? = "11-24 13:00:02:100 rec start riid:9 uid:10600 session:1 src:MIC not silenced pack:com.other.mic",
        unread: OtherRecordersWhy = OtherRecordersWhy.UNREAD,
    ): Run {
        var dumps = 0
        val text = OtherRecordersLive.answer(seen(caps), unread, own) { dumps++; dump }
        return Run(text, dumps)
    }

    private fun why(r: Run) = OtherRecorders.fallbackWhy(r.text)

    private fun named(text: String?): List<String> = RecordingClients.concurrentPackages(text, own, 0L, 1L, ZoneOffset.UTC)

    @Test fun `nobody else recording gives an empty answer and no dump`() {
        val r = run(listOf(cap(2000, 4), cap(10050, 1999)))
        assertEquals(0, r.dumps)
        assertEquals(emptyList<String>(), named(r.text))
        assertTrue(r.text!!.isNotBlank())
    }

    @Test fun `an empty live list is a read of nobody, no dump`() {
        val r = run(emptyList())
        assertEquals(0, r.dumps)
        assertEquals(emptyList<String>(), named(r.text))
    }

    @Test fun `another app holding a call source is named exactly as the dump would name it, no dump`() {
        val r = run(listOf(cap(10188, 4)))
        assertEquals(0, r.dumps)
        val viaDump = "11-24 13:00:02:100 rec start riid:101 uid:10188 session:1234 src:VOICE_CALL not silenced pack:com.google.android.dialer"
        assertEquals(named(viaDump), named(r.text))
        assertEquals(listOf("com.google.android.dialer"), named(r.text))
    }

    @Test fun `our own app's capture is never named`() {
        val r = run(listOf(cap(10345, 4)))
        assertEquals(0, r.dumps)
        assertEquals(emptyList<String>(), named(r.text))
    }

    @Test fun `an anonymised list cannot see others so the dump answers`() {
        val r = run(listOf(cap(-1, 4)))
        assertEquals(1, r.dumps)
        assertTrue(r.text!!.contains("pack:com.other.mic"))
    }

    @Test fun `an unread list falls back to the dump`() {
        val r = run(null)
        assertEquals(1, r.dumps)
    }

    @Test fun `another app on a non call source may have started before the call so the dump decides`() {
        val r = run(listOf(cap(10600, 1)))
        assertEquals(1, r.dumps)
    }

    @Test fun `a uid with no or several packages cannot be named so the dump decides`() {
        assertEquals(1, run(listOf(cap(10500, 4))).dumps)
        assertEquals(1, run(listOf(cap(10999, 4))).dumps)
    }

    @Test fun `a dump that gives nothing stays nothing`() {
        assertNull(run(null, dump = null).text)
    }

    @Test fun `ten reads with nobody recording run no dump at all`() {
        var dumps = 0
        repeat(10) { OtherRecordersLive.answer(seen(listOf(cap(2000, 4))), OtherRecordersWhy.UNREAD, own) { dumps++; null } }
        assertEquals(0, dumps)
    }


    @Test fun `every fallback carries its reason and the dump text after it`() {
        val a = run(listOf(cap(-1, 4)))
        assertEquals(OtherRecordersWhy.ANONYMISED, why(a))
        assertTrue(a.text!!.contains("pack:com.other.mic"))
        assertEquals(OtherRecordersWhy.UNREAD, why(run(null)))
        assertEquals(OtherRecordersWhy.TIMED_OUT, why(run(null, unread = OtherRecordersWhy.TIMED_OUT)))
        assertEquals(OtherRecordersWhy.THREW, why(run(null, unread = OtherRecordersWhy.THREW)))
        assertEquals(OtherRecordersWhy.BUSY, why(run(null, unread = OtherRecordersWhy.BUSY)))
        assertEquals(OtherRecordersWhy.NON_CALL_SOURCE, why(run(listOf(cap(10600, 1)))))
        assertEquals(OtherRecordersWhy.UNNAMED_UID, why(run(listOf(cap(10500, 4)))))
        assertEquals(OtherRecordersWhy.INACTIVE, why(run(listOf(VoipCallCandidates.RawCap(10188, 4, false, active = false)))))
    }

    @Test fun `a live answer and an old recorder's answer have no reason`() {
        assertNull(why(run(listOf(cap(2000, 4)))))
        assertNull(OtherRecorders.fallbackWhy("11-24 13:00:02:100 rec start riid:1 uid:1 session:1 src:MIC not silenced pack:x"))
        assertNull(OtherRecorders.fallbackWhy("${OtherRecordersLive.FALLBACK_PREFIX}made_up\nrest"))
    }

    @Test fun `every reason has a code the app can read back and its own sentence`() {
        OtherRecordersWhy.entries.forEach {
            assertEquals(it, OtherRecorders.fallbackWhy(OtherRecordersLive.FALLBACK_PREFIX + it.code + "\n"))
        }
        assertEquals(OtherRecordersWhy.entries.size, OtherRecordersWhy.entries.map { it.line }.toSet().size)
    }

    @Test fun `a silenced call source keeps its silenced word and is named as the dump names it`() {
        val r = run(listOf(VoipCallCandidates.RawCap(10188, 4, true, active = true)))
        assertEquals(0, r.dumps)
        assertTrue(r.text!!, r.text!!.contains(" silenced pack:") && !r.text!!.contains("not silenced"))
        val viaDump = "11-24 13:00:02:100 rec start riid:101 uid:10188 session:1 src:VOICE_CALL silenced pack:com.google.android.dialer"
        assertEquals(named(viaDump), named(r.text))
    }

    @Test fun `the app and the recorder ask for and read the same key and marker`() {
        assertEquals("audio_recording_clients", OtherRecordersLive.DUMP_KEY)
        assertTrue(run(listOf(cap(2000, 4))).text!!.startsWith(OtherRecordersLive.LIVE_MARKER))
    }
}
