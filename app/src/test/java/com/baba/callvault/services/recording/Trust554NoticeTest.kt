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

/** BabApps #554 §7: ReadinessNoticeTest's (b)/(d) rows, CallSamples (C1/C2) and OutageNoticeLedgerTest (C3). */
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

    private class MemStore : OutageNoticeLedger.Store {
        var state: OutageNoticeLedger.State? = null
        override fun load() = state
        override fun save(state: OutageNoticeLedger.State?) { this.state = state }
    }

    @Test
    fun `the first event of an outage alerts, the rest fold, R1 after a miss folds, a live tick clears`() {
        val store = MemStore()
        val l = OutageNoticeLedger(store)
        l.outageStarted(1_000)
        assertEquals(OutageNoticeLedger.Act.ALERT, l.onEvent(OutageNoticeLedger.Kind.SEEN, 2_000).first)
        assertEquals(OutageNoticeLedger.Act.FOLD, l.onEvent(OutageNoticeLedger.Kind.POSSIBLE, 3_000).first)
        val (act, state) = l.onEvent(OutageNoticeLedger.Kind.R1, 4_000)
        assertEquals(OutageNoticeLedger.Act.FOLD, act)
        assertEquals(1, state.seen)
        assertEquals(1, state.possible)
        assertEquals(1_000, state.outageStartMs)
        l.onLive()
        assertNull(store.state)
        assertEquals(OutageNoticeLedger.Act.ALERT, l.onEvent(OutageNoticeLedger.Kind.R1, 9_000).first)
    }

    @Test
    fun `a new process in the same outage keeps folding (the ledger is restored from its store)`() {
        val store = MemStore()
        OutageNoticeLedger(store).onEvent(OutageNoticeLedger.Kind.R1, 1_000)
        assertEquals(OutageNoticeLedger.Act.FOLD, OutageNoticeLedger(store).onEvent(OutageNoticeLedger.Kind.SEEN, 2_000).first)
    }
}
