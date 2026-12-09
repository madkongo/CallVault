/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.R
import com.baba.callvault.services.recording.AppCallMissWatch.Evidence
import com.baba.callvault.services.recording.ReadinessWifiWords.RestartWords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #554 §7: ReadinessNoticeTest's (b)/(d) rows, CallSamples (C1/C2) and OutageNoticeLedgerTest (C3). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class Trust554NoticeTest {

    // ---- (b) NEEDS_WIFI_TO_RESTART split three ways ----

    @Test
    fun `restart words - a different boot proves the restart, no proof says until Wi-Fi, offline off keeps today's text`() {
        assertEquals(RestartWords.RESTARTED, ReadinessWifiWords.restartWords(offlineOn = true, armedBoot = 41, nowBoot = 42))
        assertEquals(RestartWords.NO_PROOF, ReadinessWifiWords.restartWords(offlineOn = true, armedBoot = 42, nowBoot = 42))
        assertEquals(RestartWords.NO_PROOF, ReadinessWifiWords.restartWords(offlineOn = true, armedBoot = null, nowBoot = 42))
        assertEquals(RestartWords.NO_PROOF, ReadinessWifiWords.restartWords(offlineOn = true, armedBoot = 41, nowBoot = null))
        assertEquals(RestartWords.TODAY, ReadinessWifiWords.restartWords(offlineOn = false, armedBoot = 41, nowBoot = 42))
        assertEquals(R.string.readiness_restart_title, ReadinessWifiWords.restartTitle(RestartWords.RESTARTED))
        assertEquals(R.string.readiness_until_wifi_text, ReadinessWifiWords.restartText(RestartWords.NO_PROOF))
        assertNull(ReadinessWifiWords.restartText(RestartWords.TODAY))
    }

    @Test
    fun `the start-failed notice - NEEDS_WIFI family, Allow prompt or latch, anything else today's text`() {
        for (n in listOf(ReadinessNotice.NEEDS_WIFI, ReadinessNotice.NEEDS_WIFI_TO_RESTART, ReadinessNotice.NEEDS_WIFI_ADBD_STOPPED)) {
            assertEquals(R.string.recording_error_start_failed_no_wifi, ReadinessWifiWords.startFailedText(n, refusalLatched = false))
        }
        assertEquals(R.string.recording_error_start_failed_allow_wifi, ReadinessWifiWords.startFailedText(ReadinessNotice.WIFI_UP_ALLOW_PROMPT, false))
        assertEquals(R.string.recording_error_start_failed_allow_wifi, ReadinessWifiWords.startFailedText(ReadinessNotice.STUCK, refusalLatched = true))
        assertEquals(R.string.recording_error_start_failed, ReadinessWifiWords.startFailedText(ReadinessNotice.STUCK, false))
        assertEquals(R.string.recording_error_start_failed, ReadinessWifiWords.startFailedText(null, false))
    }

    @Test
    fun `D2 - Allow this Wi-Fi only where the app's own write works, otherwise Open Wireless debugging alone`() {
        assertTrue(ReadinessWifiWords.offersAllowButton(appWriteRefused = false))
        assertFalse(ReadinessWifiWords.offersAllowButton(appWriteRefused = true))
    }

    // ---- C1/C2: the evidence across the call ----

    private val voiceComm = listOf(android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION)

    private fun samples(vararg reads: Pair<List<Int>?, Boolean?>): CallSamples =
        reads.foldIndexed(CallSamples()) { i, s, r -> s.with(r.first, r.second, atMs = (i + 1) * 5_000L, sinceMs = 0L) }

    @Test
    fun `SEEN needs two consecutive call captures while in communication`() {
        assertEquals(Evidence.SEEN, samples(voiceComm to true, voiceComm to true).summary(10_000))
    }

    @Test
    fun `a single capture (a raise-to-ear voice note) is NONE`() {
        assertEquals(Evidence.NONE, samples(voiceComm to true, emptyList<Int>() to true, voiceComm to true).summary(15_000))
    }

    @Test
    fun `issue 29 - voicemail playback in communication mode with no capture is NONE`() {
        assertEquals(Evidence.NONE, samples(emptyList<Int>() to true, emptyList<Int>() to true).summary(10_000))
    }

    @Test
    fun `a capture outside IN_COMMUNICATION does not count`() {
        assertEquals(Evidence.NONE, samples(voiceComm to false, voiceComm to false).summary(10_000))
    }

    @Test
    fun `an unreadable read or none at all is UNREADABLE, a hole is INCOMPLETE - never a claim`() {
        assertEquals(Evidence.UNREADABLE, samples(null to true, voiceComm to true).summary(10_000))
        assertEquals(Evidence.UNREADABLE, samples(voiceComm to null).summary(5_000))
        assertEquals(Evidence.UNREADABLE, CallSamples().summary(5_000))
        assertEquals(Evidence.INCOMPLETE, samples(emptyList<Int>() to true).summary(60_000))
    }

    // ---- C3: one notice per outage ----

    private class MemStore(var ok: Boolean = true) : OutageNoticeLedger.Store {
        var state: OutageNoticeLedger.State? = null
        override fun load() = state
        override fun save(state: OutageNoticeLedger.State?): Boolean { if (ok) this.state = state; return ok }
    }

    private class Clock(var now: Long = 1_000L, var boot: Int = 7)

    private fun ledger(store: MemStore, clock: Clock = Clock(), lines: MutableList<String> = mutableListOf()) =
        OutageNoticeLedger(store, { clock.now }, { clock.boot }, { lines += it.render() })

    @Test
    fun `the first event alerts until its notice was shown, the rest fold, a live tick clears`() {
        val store = MemStore()
        val l = ledger(store)
        l.outageStarted()
        assertEquals(OutageNoticeLedger.Act.ALERT, l.record(OutageNoticeLedger.Kind.SEEN).first)
        assertEquals("not shown yet: still alerts (sf H1)", OutageNoticeLedger.Act.ALERT, l.record(OutageNoticeLedger.Kind.SEEN).first)
        l.markAlerted()
        val (act, state) = l.record(OutageNoticeLedger.Kind.POSSIBLE)
        assertEquals(OutageNoticeLedger.Act.FOLD, act)
        assertEquals(2, state.seen)
        assertEquals(1, state.possible)
        assertTrue(OutageMissNotice.r1Folds(l))
        l.onLive()
        assertNull(store.state)
        assertFalse(OutageMissNotice.r1Folds(l))
    }

    @Test
    fun `a new process in the same outage keeps folding (the ledger is restored from its store)`() {
        val store = MemStore()
        val clock = Clock()
        ledger(store, clock).apply { record(OutageNoticeLedger.Kind.R1); markAlerted() }
        assertEquals(OutageNoticeLedger.Act.FOLD, ledger(store, clock).record(OutageNoticeLedger.Kind.SEEN).first)
    }

    @Test
    fun `M-8 - an outage of another boot or older than a day is stale - dropped, said, and the next event alerts`() {
        for (change in listOf<Clock.() -> Unit>({ boot = 8 }, { now += OutageNoticeLedger.MAX_AGE_MS }, { now -= 5_000 })) {
            val store = MemStore()
            val clock = Clock()
            val lines = mutableListOf<String>()
            ledger(store, clock, lines).apply { record(OutageNoticeLedger.Kind.R1); markAlerted() }
            clock.change()
            assertEquals(OutageNoticeLedger.Act.ALERT, ledger(store, clock, lines).record(OutageNoticeLedger.Kind.SEEN).first)
            assertTrue(lines.toString(), lines.any { it.startsWith("OUTAGE_LEDGER stale-dropped") })
        }
    }

    @Test
    fun `sf M3 - a write that did not land is said always-on`() {
        val lines = mutableListOf<String>()
        ledger(MemStore(ok = false), lines = lines).record(OutageNoticeLedger.Kind.SEEN)
        assertTrue(lines.toString(), lines.any { it.startsWith("OUTAGE_LEDGER write-failed") })
    }

    @Test
    fun `H-3 - the outage notice text - S-11 for the first SEEN miss, S-10 count and time on a fold, S-15 for a possible one`() {
        val loc = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val st = OutageNoticeLedger.State(0, 1, alerted = true, seen = 3, possible = 1, lastSeenAtMs = 5L)
        val first = OutageMissNotice.text(loc, OutageNoticeLedger.Act.ALERT, OutageNoticeLedger.Kind.SEEN, st, "REASON") { "10:05" }
        assertEquals(loc.getString(R.string.outage_app_call_missed_text, "10:05", "REASON"), first)
        val fold = OutageMissNotice.text(loc, OutageNoticeLedger.Act.FOLD, OutageNoticeLedger.Kind.SEEN, st, "REASON") { "10:05" }
        assertTrue(fold, fold.startsWith("REASON"))
        assertTrue(fold, fold.contains(loc.getString(R.string.outage_app_calls_missed, 3, "10:05")))
        assertTrue(fold, fold.contains(loc.getString(R.string.outage_calls_may_have_been_missed)))
        val possible = OutageMissNotice.text(loc, OutageNoticeLedger.Act.ALERT, OutageNoticeLedger.Kind.POSSIBLE, st, "REASON") { "x" }
        assertTrue(possible, possible.startsWith(loc.getString(R.string.outage_calls_may_have_been_missed)))
    }

    @Test
    fun `R2-M2 - an outage notice that throws is said always-on and the plain missed-call notice still goes out`() {
        val said = mutableListOf<String>()
        var plain = 0
        OutageMissNotice.notifyOrFallback(
            OutageNoticeLedger.Kind.SEEN,
            notify = { throw IllegalStateException("prefs commit") },
            fallback = { plain++ },
            say = { said += it.render() },
        )
        assertEquals(1, plain)
        assertEquals(said.toString(), 1, said.size)
        assertTrue(said.toString(), said[0].startsWith("OUTAGE_NOTICE failed"))
        assertFalse("no exception message (may carry data) in the line", said[0].contains("prefs commit"))

        said.clear()
        plain = 0
        OutageMissNotice.notifyOrFallback(OutageNoticeLedger.Kind.POSSIBLE, notify = { true }, fallback = { plain++ }, say = { said += it.render() })
        assertEquals(0, plain)
        assertTrue(said.isEmpty())
    }
}
