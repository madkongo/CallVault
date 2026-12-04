/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.utils.SetupJournal
import io.mockk.every
import io.mockk.mockk
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G12-B2 A1 (BabApps #484): the transport's always-on lines are typed, and each keeps the bytes it had. The goldens below spell the OLD
 * text out literally (or rebuild it with the old formula), so a template that drifts fails here; the sink tests go through the real
 * writer, where the report redactor sees the line.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AdbTransportTypedLinesTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun events(): String {
        AlwaysOnWriter.drainForTest()
        return UsbDebuggingEvents.readForReport(context).orEmpty()
    }

    // ---- words that mirror a closed set: each constant's text, spelled by the enum itself ----

    @Test
    fun `every Auto Blocker verdict has a word that renders its text`() {
        for (v in AutoBlockerVerdict.entries) assertEquals(v.name, v.text, AdbWords.verdict(v).render())
    }

    @Test
    fun `every revival reason has a word that renders its text`() {
        for (r in AdbdRevivalReason.entries) assertEquals(r.name, r.text, AdbWords.reason(r).render())
    }

    @Test
    fun `the cycle guard and the back-off say their old sentences`() {
        assertEquals("a recorder is connected, so adbd is up whatever its property says", AdbdCycleGuard.blockReason(callInProgress = false, recorderConnected = true))
        assertEquals(
            "the call state could not be read, so it counts as a call (a cycle would drop the recorder)",
            AdbdCycleGuard.blockReason(callInProgress = null, recorderConnected = false),
        )
        assertEquals("a call is in progress (a cycle would drop the recorder)", AdbdCycleGuard.blockReason(callInProgress = true, recorderConnected = false))
        assertEquals(null, AdbdCycleGuard.blockReason(callInProgress = false, recorderConnected = false))
        val backoff = AdbdRevivalBackoff()
        backoff.onCycleEnded(now = 1_000L, adbdRunning = false)
        val left = (backoff.nextAllowedMs - 2_000L) / 1000
        assertEquals("the last cycle was recently, next one allowed in ${left}s", backoff.blockReason(2_000L))
    }

    @Test
    fun `the Shizuku veto says its old sentences, and the identity keeps its uid and version`() {
        assertEquals("uid unknown (no server): kept as a veto", ShizukuVeto.describe(null, "no server"))
        assertEquals("uid 0: not a veto (a root server does not live in adbd)", ShizukuVeto.describe(0, "uid=0 version=13"))
        assertEquals("uid 2000: a veto (adbd's child)", ShizukuVeto.describe(2000, "uid=2000 version=13"))
        assertEquals("uid=2000 version=13", AdbWords.shizukuIdentity("uid=2000 version=13").render())
        assertEquals("identity unreadable: no answer within 1500ms", AdbWords.shizukuIdentity("identity unreadable: no answer within 1500ms").render())
    }

    @Test
    fun `the revival inputs keep the bytes of the old line`() {
        val reads = RevivalReads(
            adbdRaw = "stopped", usbOn = true, usbSource = "setting=1, shellRead=null", wirelessDebuggingOn = true, wifi = WifiState.CONNECTED,
            hasGrant = true, callerMayEnable = true, userTurnedWirelessDebuggingOff = false,
            shizuku = ShizukuProbe(true, "uid=2000 version=13"), mode = PrivilegedMode.STANDALONE,
            streak = AdbdStoppedStreak(checks = 3, stoppedForMs = 125_000L),
        )
        val v = AdbdRevivalWiring.decide(reads)
        val old = "reason=\"${v.decision.reason.text}\"; adbd=STOPPED (init.svc.adbd=stopped), " +
            "usbOn=true (setting=1, shellRead=null), wd=true, wifi=CONNECTED, grant=true, " +
            "mayEnable=true (callerMayEnable=true, userOff=false), " +
            "mode=STANDALONE, shizukuRunning=true (uid=2000 version=13), " +
            "shizukuVeto=uid 2000: a veto (adbd's child), " +
            "wdReleasedByUs=false, wdUnknownEnableSpent=false, loopbackArmed=false, " +
            "autoBlocker=false, stoppedChecks=3, stoppedFor=125000ms"
        assertEquals(old, v.inputs)
    }

    @Test
    fun `an unreadable switch and no Shizuku server read as they did`() {
        val reads = RevivalReads(
            adbdRaw = "", usbOn = false, usbSource = "setting=0, shellRead=true", wirelessDebuggingOn = false, wdUnknown = true, wifi = WifiState.NOT_CONNECTED,
            hasGrant = false, callerMayEnable = false, userTurnedWirelessDebuggingOff = true,
            shizuku = ShizukuProbe(false, "no server"), mode = PrivilegedMode.STANDALONE,
            streak = AdbdStoppedStreak(checks = 1, stoppedForMs = 0L),
        )
        val v = AdbdRevivalWiring.decide(reads)
        val old = "reason=\"${v.decision.reason.text}\"; adbd=UNKNOWN (init.svc.adbd=(empty)), " +
            "usbOn=false (setting=0, shellRead=true), wd=false (unreadable), wifi=NOT_CONNECTED, grant=false, " +
            "mayEnable=false (callerMayEnable=false, userOff=true), " +
            "mode=STANDALONE, shizukuRunning=false (no server), " +
            "wdReleasedByUs=false, wdUnknownEnableSpent=false, loopbackArmed=false, " +
            "autoBlocker=false, stoppedChecks=1, stoppedFor=0ms"
        assertEquals(old, v.inputs)
    }

    @Test
    fun `a revival cause keeps its words and its number`() {
        assertEquals("Shizuku stopped", AdbWords.cause("Shizuku stopped").render())
        assertEquals("launch attempt 3 (adbd stopped)", AdbWords.cause("launch attempt 3 (adbd stopped)").render())
        assertEquals("early check (Wi-Fi joined)", AdbWords.cause("early check (Wi-Fi joined)").render())
        for (t in AdbdEarlyCheckTrigger.entries) assertEquals("early check (${t.label})", AdbWords.cause("early check (${t.label})").render())
        assertEquals("the mode change to Shizuku", AdbWords.cause("the mode change to Shizuku").render())
    }

    @Test
    fun `a cause that is not ours never reaches a line as it was given`() {
        val rendered = AdbWords.cause("Dana Cohen 0501234567").render()
        assertFalse(rendered, rendered.contains("Dana"))
        assertFalse(rendered, rendered.contains("Cohen"))
        assertFalse(rendered, rendered.contains("0501234567"))
    }

    @Test
    fun `the write trail keeps the router's sentences as words and shapes what Android said`() {
        val ours = listOf(
            "recorder wrote it",
            "recorder: failed; app shell: no; app write skipped: this build refuses it",
            "recorder: unavailable; app shell wrote it",
            "recorder: refused; a call started meanwhile",
            "app write worked",
            "a call is in progress",
            "the recorder says a recording is running",
            "adb_wifi_enabled already reads 1; nothing written",
            "the recorder found adb_enabled already 1; nothing written",
            "the app shell found adb_wifi_enabled already 0; nothing written",
            "recorder: failed; app shell: no; app write worked; the recorder gave no clear answer but the shell reads adb_wifi_enabled=1",
            "recorder: failed; the recorder gave no clear answer and nothing could read adb_wifi_enabled back",
            "Samsung Auto Blocker is blocking; nothing written",
            "no Wi-Fi",
            "this build refuses the app's own write",
            "the restore plan is only for putting back our own pending switch-off",
        )
        for (t in ours) assertEquals(t, AdbWords.trail(t).render())
        // The pairing limit's value is a time in ms (604800000 by default): it takes its unit, so the redactor keeps it as a measurement.
        assertEquals(
            "the recorder found adb_allowed_connection_time already 604800000 ms; nothing written",
            AdbWords.trail("the recorder found adb_allowed_connection_time already 604800000; nothing written").render(),
        )
        val said = AdbWords.trail("recorder: failed; app shell: no; app write refused: Permission denial for Dana Cohen 0501234567").render()
        assertTrue(said, said.startsWith("recorder: failed; app shell: no; app write refused: "))
        for (secret in listOf("Dana", "Cohen", "0501234567")) assertFalse("$said holds $secret", said.contains(secret))
        val failed = AdbWords.trail("app write failed: IllegalStateException: Dana Cohen 0501234567").render()
        for (secret in listOf("Dana", "Cohen", "0501234567")) assertFalse("$failed holds $secret", failed.contains(secret))
    }

    // ---- Auto Blocker, the report line and the shell read ----

    @Test
    fun `the Auto Blocker report line keeps the old bytes`() {
        AutoBlocker.forgetLogStateForTest()
        val line = AutoBlocker.reportLine(context, nowMs = 10_000_000L)
        assertEquals("no sign of it [key=ABSENT, package com.samsung.android.rampart absent, own symptom none, paired off none]", line)
    }

    @Test
    fun `the shell read text keeps the old bytes`() {
        val read = AutoBlockerShellRead(blockedAdbCmd = 0, autoEnable = null, mainSwitch = 1, atWall = 0L, bootCount = 1)
        assertEquals("blocked_adb_cmd=0 main_switch=1 turn_on_automatically=unreadable", AutoBlocker.shellText(read))
    }

    // ---- the connect port finder ----

    @Test
    fun `the port finder says it has not run until it has`() {
        assertEquals("not run in this session", SafeLine.of(AdbLines.CP_NOT_RUN).render())
        assertEquals("1234 ports open, 2 asked, took 5 ms", SafeLine.of(AdbLines.CP_DETAIL, Arg.count(1234), Arg.count(2), Arg.ms(5), AdbWords.word(AdbLines.WORD_EMPTY)).render())
    }

    @Test
    fun `the search detail names the classic listeners it skipped as a list`() {
        val detail = SafeLine.of(
            AdbLines.CP_DETAIL, Arg.count(3), Arg.count(900), Arg.ms(4200),
            Arg.line(SafeLine.of(AdbLines.CP_DETAIL_PLAIN, Arg.list(listOf(5555, 5556).map { Arg.port(it) }, com.baba.callvault.utils.safelog.ListSep.COMMA))),
        )
        assertEquals("3 ports open, 900 asked, took 4200 ms, classic adb listeners skipped: [5555, 5556]", detail.render())
    }

    // ---- the settings writer, through the real sink ----

    @Test
    fun `a setting write line keeps its bytes and the pairing limit keeps its unit through the redactor`() {
        val result = AdbSettingsWriter.write(context, KeepPaired.SETTING, "604800000", WritePlan.APP_ONLY)
        val log = events()
        assertTrue(log, log.contains("setting write adb_allowed_connection_time=604800000 ms plan=APP_ONLY: ${result.outcome}"))
        assertFalse(log, log.contains("PHONE_REDACTED"))
    }

    @Test
    fun `a switch write line says the same words as before`() {
        AdbSettingsWriter.write(context, AdbSettingsWriter.WD, "0", WritePlan.APP_ONLY)
        val log = events()
        assertTrue(log, log.contains("setting write adb_wifi_enabled=0 plan=APP_ONLY: WRITTEN via app write (app write worked)"))
    }

    @Test
    fun `what the recorder says of a failed write never carries a name or a number into the timeline`() {
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump(any(), any()) } returns "null"
        every { recorder.setDebuggingSetting(any(), any()) } returns "failed: Dana Cohen 0501234567 refused"
        android.provider.Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1) // so the write is a real change, not "already off"
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        RecorderConnection.onBinderReceived(recorder)
        try {
            AdbSettingsWriter.write(context, AdbSettingsWriter.WD, "0", WritePlan.SHELL_FIRST)
        } finally {
            RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        }
        val log = events()
        assertTrue(log, log.contains("; the recorder said: "))
        for (secret in listOf("Dana", "Cohen", "0501234567")) assertFalse("$log holds $secret", log.contains(secret))
    }

    // ---- the USB debugging restorer ----

    @Test
    fun `a USB debugging turn-on says why, with the old words`() {
        UsbDebuggingRestorer.turnOn(context, why = "user tap")
        val log = events()
        assertTrue(log, log.contains("  turned back on (user tap): write="))
        UsbDebuggingRestorer.turnOn(context, why = "Dana Cohen")
        val other = events()
        assertFalse(other, other.contains("Dana"))
        assertTrue(other, other.contains("turned back on (unspecified): write="))
    }

    // ---- trace and decision: the timeline and the setup journal, each once ----

    @Test
    fun `a decision is in the timeline and in the setup journal once`() {
        File(context.filesDir, "setup-journal.log").delete()
        SetupJournal.init(context)
        AdbShell.forgetDecisionLogForTest()
        AdbShell.decision(context, "wifi-approve", "failed", SafeLine.of(AdbLines.EG_WIFI_FAILED))
        val journal = SetupJournal.readForReport().orEmpty()
        assertEquals(journal, 1, Regex("the approve-and-switch-on write did not go through").findAll(journal).count())
        assertTrue(journal, journal.contains("[I] CV:AdbShell: Wi-Fi approval: the approve-and-switch-on write did not go through"))
        assertTrue(events().contains("event: Wi-Fi approval: the approve-and-switch-on write did not go through"))
        AdbShell.forgetDecisionLogForTest()
        File(context.filesDir, "setup-journal.log").delete()
        SetupJournal.init(context)
    }

    // ---- no private value reaches a transport line ----

    @Test
    fun `a pairing code, a host and a Wi-Fi name never reach an always-on transport line`() {
        val secrets = listOf("483920", "192.168.1.5", "Dana's iPhone")
        val said = SafeLine.of(AdbLines.CN_WHAT_WD_HOST, Arg.host("192.168.1.5"), Arg.port(40123)).render()
        for (secret in secrets) assertFalse("$said holds $secret", said.contains(secret))
        assertTrue(said, said.contains("<ip:private>"))
        assertEquals("Wireless debugging <ip:private>:40123 (switch read off)", said)
    }

    @Test
    fun `an empty usb state prints as empty and an unknown one as a question mark`() {
        assertEquals("", AdbWords.usbState("").render())
        assertEquals("?", AdbWords.usbState("?").render())
        assertEquals("connected,adb", AdbWords.usbState("connected,adb").render())
    }
}
