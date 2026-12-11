/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import android.media.AudioManager
import android.os.PowerManager
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.DebugFaults
import com.baba.callvault.services.recording.CallActivity
import com.baba.callvault.services.recording.CallActivity.AudioModeRead
import com.baba.callvault.services.recording.CallActivity.CallSignals
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * G10 §11 C `CallSignalsTest`: `readDetailed` tri-state; each `RunYield` row; the mode-only bound with readable signals (2 h);
 * a signal UNREAD for the whole episode is left out (r2 M7); the 6 h hard bound with a signal flipping between READ and
 * UNREAD; the episode store across a process restart and a boot-count change.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallSignalsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val h = 60L * 60 * 1000

    @Before
    fun setUp() = reset()

    @After
    fun tearDown() = reset()

    private fun reset() {
        DebugFaults.readForTest = null
        RunYield.reader = RunYield::readPlatform
        RunYield.EpisodeStore.write(context, null)
        context.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_NORMAL
        shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_IDLE)
    }

    private fun signals(
        mode: AudioModeRead = AudioModeRead.NORMAL,
        notice: Boolean? = false, voip: Boolean? = false, managed: Boolean? = false,
        telecom: Boolean? = false, telephony: Boolean? = false, ring: Boolean? = false,
    ) = CallSignals(notice, voip, mode, managed, telecom, telephony, ring)

    private fun decide(
        s: CallSignals, kind: RunKind = RunKind.SWEEP, thermal: Int? = PowerManager.THERMAL_STATUS_NONE,
        saver: Boolean? = false, charging: Boolean? = true, episode: RunYield.Episode? = null, boot: Int? = 7, now: Long = 10 * h,
    ) = RunYield.reasonNow(kind, s, thermal, saver, charging, episode, boot, now)

    // ── readDetailed ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `readDetailed reads the audio mode and the telephony state as their own tri-state signals`() {
        val idle = CallActivity.readDetailed(context)
        assertEquals(AudioModeRead.NORMAL, idle.audioMode)
        assertEquals(false, idle.telephonyNotIdle)
        assertEquals(false, idle.recordingNotice)

        context.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_IN_COMMUNICATION
        shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_OFFHOOK)
        val up = CallActivity.readDetailed(context)
        assertEquals(AudioModeRead.NOT_NORMAL, up.audioMode)
        assertEquals(true, up.telephonyNotIdle)
        assertEquals("isActive is unchanged and agrees", true, CallActivity.isActive(context))
    }

    // ── The rows ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun `every strong signal true is a call for every kind`() {
        listOf(
            signals(notice = true), signals(voip = true), signals(managed = true),
            signals(telecom = true), signals(telephony = true), signals(ring = true),
        ).forEach { s ->
            listOf(RunKind.TAP, RunKind.CLIP, RunKind.AFTER_CALL, RunKind.SWEEP, RunKind.SUMMARY).forEach { k ->
                assertEquals("$s / $k", YieldReason.CALL, decide(s, kind = k).reason)
            }
        }
    }

    @Test
    fun `a quiet phone yields to nothing`() {
        assertNull(decide(signals()).reason)
    }

    @Test
    fun `heat is HOT for unattended runs and never for a tap or a clip`() {
        assertEquals(YieldReason.HOT, decide(signals(), thermal = PowerManager.THERMAL_STATUS_SEVERE).reason)
        assertEquals(YieldReason.HOT, decide(signals(), kind = RunKind.AFTER_CALL, thermal = PowerManager.THERMAL_STATUS_CRITICAL).reason)
        assertNull(decide(signals(), thermal = PowerManager.THERMAL_STATUS_MODERATE).reason)
        assertNull(decide(signals(), kind = RunKind.TAP, thermal = PowerManager.THERMAL_STATUS_SEVERE).reason)
        assertNull(decide(signals(), kind = RunKind.CLIP, thermal = PowerManager.THERMAL_STATUS_SEVERE).reason)
        assertNull("an unread thermal status is not hot", decide(signals(), thermal = null).reason)
    }

    @Test
    fun `Saver is SAVER only with the charger READ false`() {
        assertEquals(YieldReason.SAVER, decide(signals(), saver = true, charging = false).reason)
        assertNull("on a charger", decide(signals(), saver = true, charging = true).reason)
        assertNull("charging unread is not 'no charger'", decide(signals(), saver = true, charging = null).reason)
        assertNull("Saver unread", decide(signals(), saver = null, charging = false).reason)
        assertNull("a tap", decide(signals(), kind = RunKind.TAP, saver = true, charging = false).reason)
    }

    @Test
    fun `every unread signal is not a call and says so once per run`() {
        val all = signals(mode = AudioModeRead.UNREAD, managed = null, telecom = null, telephony = null)
        val d = decide(all)
        assertNull(d.reason)
        assertTrue(d.allUnread)
        assertTrue(d.lines.single().render(), d.lines.single().render().startsWith("yield read unread: mode"))

        DebugFaults.readForTest = { "tx_call_up=unread" }
        fun told() = UsbDebuggingEvents.readForReport(context).orEmpty().split("yield read unread:").size - 1
        val before = told()
        val watch = RunYield.Watch(RunKind.SWEEP)
        assertNull(watch.reason(context))
        assertNull(watch.reason(context))
        assertEquals("once per run", before + 1, told())
    }

    // ── The mode-only episode ────────────────────────────────────────────────────────────────

    @Test
    fun `mode held with readable signals is a call for 2 h then not, with one line`() {
        val mode = signals(mode = AudioModeRead.NOT_NORMAL)
        val start = decide(mode, now = 1 * h)
        assertEquals(YieldReason.CALL, start.reason)
        val ep = start.episode!!
        assertEquals(1 * h, ep.sinceElapsedMs)
        assertEquals(YieldReason.CALL, decide(mode, episode = ep, now = 1 * h + 2 * h - 1).reason)
        val past = decide(mode, episode = ep, now = 3 * h)
        assertNull(past.reason)
        assertEquals(listOf(RunYield.LINE_MODE_2H), past.lines.map { it.render() })
        assertTrue(decide(mode, episode = past.episode, now = 3 * h + 1).lines.isEmpty())
        assertNull("NORMAL ends the episode", decide(signals(), episode = past.episode).episode)
        assertNull("a strong true ends it", decide(signals(mode = AudioModeRead.NOT_NORMAL, ring = true), episode = past.episode).episode)
    }

    @Test
    fun `a strong signal UNREAD on every read of the episode is left out, so the 2 h bound applies`() {
        // READ_PHONE_STATE missing (BabApps #444): telephony is UNREAD on every read.
        val mode = signals(mode = AudioModeRead.NOT_NORMAL, telephony = null, managed = null)
        val ep = decide(mode, now = 0).episode!!
        assertEquals(YieldReason.CALL, decide(mode, episode = ep, now = 1 * h).reason)
        val past = decide(mode, episode = ep, now = 2 * h)
        assertNull("left out: judged on the readable signals, not held for 6 h", past.reason)
        assertEquals(listOf(RunYield.LINE_MODE_2H), past.lines.map { it.render() })
    }

    @Test
    fun `a signal flipping between READ and UNREAD keeps the call only to the 6 h hard bound`() {
        val read = signals(mode = AudioModeRead.NOT_NORMAL, telephony = false)
        val unread = signals(mode = AudioModeRead.NOT_NORMAL, telephony = null)
        var ep = decide(read, now = 0).episode!!
        ep = decide(unread, episode = ep, now = 1 * h).episode!!
        assertEquals("UNREAD now, READ earlier: still a call past 2 h", YieldReason.CALL, decide(unread, episode = ep, now = 3 * h).reason)
        ep = decide(read, episode = ep, now = 4 * h).episode!!
        val bound = decide(unread, episode = ep, now = 6 * h)
        assertNull("the hard bound", bound.reason)
        assertEquals(listOf(RunYield.LINE_MODE_6H), bound.lines.map { it.render() })
        assertNull(decide(read, episode = bound.episode, now = 7 * h).reason)
        assertTrue("the line once per episode", decide(unread, episode = bound.episode, now = 8 * h).lines.isEmpty())
    }

    @Test
    fun `the episode survives a process restart and a new boot count starts a new one`() {
        var now = 5 * h
        var boot = 3
        RunYield.reader = { _, _ ->
            RunYield.Reading(signals(mode = AudioModeRead.NOT_NORMAL), PowerManager.THERMAL_STATUS_NONE, false, true, boot, now)
        }
        assertEquals(YieldReason.CALL, RunYield.Watch(RunKind.SWEEP).reason(context))
        val stored = RunYield.EpisodeStore.read(context)!!
        assertEquals(5 * h, stored.sinceElapsedMs)
        assertEquals(3, stored.bootCount)

        // A new Watch (a new worker, a new process) reads the same episode back: past 2 h it is no longer a call.
        now = 7 * h
        assertNull(RunYield.Watch(RunKind.SWEEP).reason(context))
        assertEquals(5 * h, RunYield.EpisodeStore.read(context)!!.sinceElapsedMs)

        // A reboot (a different boot count) starts a new episode, so the 2 h starts again.
        boot = 4
        now = 8 * h
        assertEquals(YieldReason.CALL, RunYield.Watch(RunKind.SWEEP).reason(context))
        assertEquals(8 * h, RunYield.EpisodeStore.read(context)!!.sinceElapsedMs)
        assertEquals(4, RunYield.EpisodeStore.read(context)!!.bootCount)
    }

    // ── The debug hooks, through the real reader ──────────────────────────────────────────────

    @Test
    fun `the tx hooks drive the real reader`() {
        DebugFaults.readForTest = { "tx_call_up=true" }
        assertEquals(RunYield.YieldVerdict.Yield(YieldReason.CALL), RunYield.verdict(context, RunKind.TAP))
        DebugFaults.readForTest = { "tx_thermal=4" }
        assertEquals(RunYield.YieldVerdict.Yield(YieldReason.HOT), RunYield.verdict(context, RunKind.SWEEP))
        assertEquals(RunYield.YieldVerdict.Continue, RunYield.verdict(context, RunKind.TAP))
        DebugFaults.readForTest = { "tx_saver=on" }
        assertEquals(RunYield.YieldVerdict.Yield(YieldReason.SAVER), RunYield.verdict(context, RunKind.AFTER_CALL))
        DebugFaults.readForTest = { "tx_call_up=false" }
        assertEquals(RunYield.YieldVerdict.Continue, RunYield.verdict(context, RunKind.SWEEP))
        DebugFaults.readForTest = { "tx_thermal=4" }
        assertNull("the 2 s call poll does not read heat", RunYield.Watch(RunKind.SWEEP).reason(context, includeHotSaver = false))
    }
}
