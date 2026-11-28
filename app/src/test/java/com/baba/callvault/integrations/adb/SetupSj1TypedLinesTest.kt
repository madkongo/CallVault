/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.ModeCapability
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.scrcpy.ServerExtractor
import com.baba.callvault.services.boot.BootDownReason
import com.baba.callvault.system.updates.PostUpdateRecovery
import com.baba.callvault.utils.SetupJournal
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupSnapshot
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.FailureText
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import com.baba.callvault.utils.safelog.templates.SetupLines
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G12-B2 SJ1 (BabApps #484): the setup lines of the ADB side are typed. Each golden spells the OLD text out with the old formula (or
 * literally) and holds the typed line to it, so a template that drifts fails here. Where a line changed on purpose (a service name, a
 * path, a message and a build string left it) the test says what the new text is. The journal tests go through the real writer, where the
 * report redactor sees the line: a long number must survive it, and nothing private may reach it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SetupSj1TypedLinesTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before fun fresh() {
        File(app.filesDir, "setup-journal.log").delete()
        SetupJournal.init(app)
    }

    @After fun clean() {
        File(app.filesDir, "setup-journal.log").delete()
        SetupJournal.init(app)
    }

    private fun journal(): String = SetupJournal.readForReport().orEmpty()

    private fun fail(message: String) = IllegalStateException(message)

    // ---- the app start ----

    @Test
    fun `the capability lines keep the old text`() {
        val mode = PrivilegedMode.STANDALONE
        val caps = setOf(ModeCapability.RESILIENT_RECORDING, ModeCapability.VOIP_RECORDING)
        assertEquals(
            "Turned back on at start (supported in $mode): ${caps.joinToString()}",
            SafeLine.of(SetupLines.APP_MODE_RESTORED, Arg.code(mode), Arg.list(caps.map { Arg.code(it) }, ListSep.COMMA)).render(),
        )
        assertEquals(
            "Turned off on start (unsupported in this mode or on Android 33): ${caps.joinToString()}",
            SafeLine.of(SetupLines.APP_MODE_TURNED_OFF, Arg.count(33), Arg.list(caps.map { Arg.code(it) }, ListSep.COMMA)).render(),
        )
    }

    @Test
    fun `a start failure line keeps the old text for a failure with no message and drops the message of one with`() {
        val plain = IllegalStateException()
        assertEquals("Retention scheduler apply failed: ${FailureText.describe(plain)}", SafeLine.of(SetupLines.APP_RETENTION_FAILED, Arg.failure(plain)).render())
        val withMessage = fail("Dana 0544557278 /sdcard/Recordings/Dana.m4a")
        val text = SafeLine.of(SetupLines.APP_RETENTION_FAILED, Arg.failure(withMessage)).render()
        assertFalse(text, text.contains("Dana") || text.contains("0544557278") || text.contains("sdcard"))
    }

    @Test
    fun `the reclaimed bytes of a big sweep survive the journal redactor`() {
        // 3.46 GB, the stranded size the 2026-08-27 sweep was written for: ten digits, which a bare number would lose to the phone rule.
        SetupLog.i(SetupTag.CALLVAULT_APPLICATION, SafeLine.of(SetupLines.APP_MODELS_RECLAIMED, Arg.bytes(3_460_000_000L)))
        val journal = journal()
        assertTrue(journal, journal.contains("Reclaimed bytes=3460000000 of superseded model files"))
        assertFalse(journal, journal.contains("PHONE_REDACTED"))
    }

    // ---- the phone's identity and the file digests are back (round 1b) ----

    @Test
    fun `the model, the ROM build and both digests reach the journal through the redactor`() {
        val old = Triple(android.os.Build.MODEL, android.os.Build.ID, android.os.Build.DISPLAY)
        try {
            org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build::class.java, "MODEL", "Pixel 8 Pro")
            org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build::class.java, "ID", "DP11.261030.003")
            org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build::class.java, "DISPLAY", "DP11.261030.003 release-keys")
            // The worst digest for the redactor: ten decimal digits, a phone-number shape.
            val digitsOnly = ByteArray(32).also { it[0] = 0x12; it[1] = 0x34; it[2] = 0x56; it[3] = 0x78; it[4] = 0x90.toByte() }
            SetupLog.i(
                SetupTag.CALLVAULT_APPLICATION,
                SafeLine.of(SetupLines.PAIR_WD_READ, Arg.status(-1), Arg.code(AdbdState.RUNNING), Arg.flag(true), Arg.count(34), Arg.deviceModel()),
            )
            SetupLog.i(SetupTag.CALLVAULT_APPLICATION, SafeLine.of(SetupLines.EXTRACT_SHA_MISMATCH, Arg.digest(digitsOnly), Arg.digest(ByteArray(32) { 0xAB.toByte() })))
            val flag = Arg.flag(true)
            SetupLog.i(
                SetupTag.SETUP_SCREEN,
                SetupSnapshot.format(SetupSnapshot.Facts(SetupSnapshot.screenWord("Wizard"), flag, Arg.status(-1), flag, Arg.romDisplay(), Arg.romBuild(), Arg.count(34), flag, flag, flag, flag)),
            )
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build::class.java, "MODEL", old.first)
            org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build::class.java, "ID", old.second)
            org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build::class.java, "DISPLAY", old.third)
        }
        val journal = journal()
        assertTrue(journal, journal.contains("WRITE_SECURE_SETTINGS=true, Android API 34, Pixel 8 Pro"))
        assertTrue(journal, journal.contains("SHA-256 mismatch: expected=12345:67890 actual=ababa:babab"))
        assertTrue(journal, journal.contains("rom=DP11:261030:003 release-keys (DP11:261030:003) Android API 34"))
        assertFalse(journal, journal.contains("PHONE_REDACTED"))
    }

    @Test
    fun `a server file that is not the bundled one logs both digests, 10 hex each`() {
        val file = File(app.cacheDir, "wrong-server.jar").also { it.writeText("not the scrcpy server") }
        assertFalse(ServerExtractor.verifyServerHash(file))
        val line = journal().lines().single { it.contains("SHA-256 mismatch") }
        assertTrue(line, Regex("""SHA-256 mismatch: expected=([0-9a-f]{5}:[0-9a-f]{5}|\?) actual=[0-9a-f]{5}:[0-9a-f]{5}$""").containsMatchIn(line))
    }

    // ---- mDNS ----

    @Test
    fun `the mDNS lines keep the old text, without the service name`() {
        val type = "_adb-tls-pairing._tcp"
        assertEquals("[probe] discoverServices($type) called", SafeLine.of(SetupLines.MDNS_DISCOVER_CALLED, Arg.code(MdnsLabel.PROBE), Arg.code(MdnsService.PAIRING)).render())
        assertEquals("Discovering _adb-tls-connect._tcp", SafeLine.of(SetupLines.MDNS_DISCOVERING, Arg.code(MdnsService.CONNECT)).render())
        assertEquals("[discovery] discovery started for $type", SafeLine.of(SetupLines.MDNS_STARTED, Arg.code(MdnsLabel.DISCOVERY), Arg.code(MdnsService.PAIRING)).render())
        assertEquals("Discovery could not start for $type (error 3)", SafeLine.of(SetupLines.MDNS_START_FAILED, Arg.code(MdnsService.PAIRING), Arg.status(3)).render())
        assertEquals("[probe] Discovery could not stop for $type (error 0)", SafeLine.of(SetupLines.MDNS_STOP_FAILED_LABELLED, Arg.code(MdnsLabel.PROBE), Arg.code(MdnsService.PAIRING), Arg.status(0)).render())
        assertEquals("No _adb-tls-connect._tcp service accepted within 12000ms", SafeLine.of(SetupLines.MDNS_NOTHING_ACCEPTED, Arg.code(MdnsService.CONNECT), Arg.ms(12_000)).render())
        assertEquals(
            "No _adb-tls-connect._tcp service accepted within 12000ms (4 more times since the last report)",
            SafeLine.of(SetupLines.MDNS_NOTHING_ACCEPTED_REPEATS, Arg.code(MdnsService.CONNECT), Arg.ms(12_000), Arg.count(4)).render(),
        )
    }

    @Test
    fun `an accepted or dropped service names its host by class and never its name`() {
        val host = "192.168.1.77"
        val accepted = SafeLine.of(SetupLines.MDNS_ACCEPTED, Arg.host(host), Arg.port(41234)).render()
        assertEquals("Accepted a service at ${TraceText.scrubHosts(host)}:41234", accepted)
        assertFalse(accepted, accepted.contains("192.168") || accepted.contains("adb-"))
        assertEquals(
            "Dropped a service at ${TraceText.scrubHosts(host)}:41234 — ${MdnsServiceVerdict.HOST_NOT_ON_THIS_DEVICE}",
            SafeLine.of(SetupLines.MDNS_DROPPED, Arg.host(host), Arg.port(41234), Arg.code(MdnsServiceVerdict.HOST_NOT_ON_THIS_DEVICE)).render(),
        )
        assertEquals(
            "Dropped a service at no address:41234 — ${MdnsServiceVerdict.HOST_UNRESOLVED}",
            SafeLine.of(SetupLines.MDNS_DROPPED_NO_ADDRESS, Arg.port(41234), Arg.code(MdnsServiceVerdict.HOST_UNRESOLVED)).render(),
        )
    }

    // ---- the pairing service ----

    @Test
    fun `the pairing lines keep the old text and carry no code`() {
        assertEquals(
            "Pairing code submitted (6 chars) to 127.0.0.1:41234 at +1520ms",
            SafeLine.of(SetupLines.PAIR_CODE_SUBMITTED, Arg.count(6), Arg.port(41234), Arg.ms(1520)).render(),
        )
        assertEquals("pairing service port: 41234, 880ms after discovery began", SafeLine.of(SetupLines.PAIR_SERVICE_PORT, Arg.status(41234), Arg.ms(880)).render())
        assertEquals("pairing service port: -1, 880ms after discovery began", SafeLine.of(SetupLines.PAIR_SERVICE_PORT, Arg.status(-1), Arg.ms(880)).render())
        assertEquals("pair() returned true after 2100ms", SafeLine.of(SetupLines.PAIR_RETURNED, Arg.flag(true), Arg.ms(2100)).render())
        assertEquals("pair() returned an exception (IOException) after 2100ms", SafeLine.of(SetupLines.PAIR_RETURNED_EXCEPTION, Arg.cls(java.io.IOException()), Arg.ms(2100)).render())
        val read = SafeLine.of(
            SetupLines.PAIR_WD_READ, Arg.status(-1), Arg.code(AdbdState.STOPPED), Arg.flag(false), Arg.count(37), Arg.line(SafeLine.of(SetupLines.SNAPSHOT_UNREAD)),
        ).render()
        assertEquals("adb_wifi_enabled=-1 (-1 = key absent), init.svc.adbd=STOPPED, WRITE_SECURE_SETTINGS=false, Android API 37, ?", read)
    }

    // ---- the connect port search, the USB default, the offline switch ----

    @Test
    fun `the connect port lines keep the old text`() {
        assertEquals(
            "mDNS found no connect port (init.svc.mdnsd: running); searching 40 loopback ports (resuming a cut-short search, pass 2)",
            SafeLine.of(SetupLines.CP_SEARCHING_RESUMING, AdbWords.mdnsd("running"), Arg.count(40), Arg.seq(2)).render(),
        )
        assertEquals(
            "mDNS found no connect port (init.svc.mdnsd: running); searching 40 loopback ports, starting at the last good port :37001",
            SafeLine.of(SetupLines.CP_SEARCHING_FROM_LAST_GOOD, AdbWords.mdnsd("running"), Arg.count(40), Arg.port(37001)).render(),
        )
        assertEquals("Connect port :37001 from the last good port", SafeLine.of(SetupLines.CP_CONNECT_PORT, Arg.port(37001), AdbWords.word(AdbLines.CP_SRC_LAST_GOOD), AdbWords.word(AdbLines.WORD_EMPTY)).render())
    }

    @Test
    fun `the USB default lines keep the old text and a list of functions is shaped`() {
        assertEquals(
            "Default USB Configuration from sys.usb.config='mtp,adb': ${UsbDefaultMode.FILE_TRANSFER}",
            SafeLine.of(SetupLines.USB_FROM_PROPERTY, Arg.usbFunctions("mtp,adb"), Arg.code(UsbDefaultMode.FILE_TRANSFER)).render(),
        )
        val odd = SafeLine.of(SetupLines.USB_FROM_PROPERTY, Arg.usbFunctions("mtp,Dana_phone"), Arg.code(UsbDefaultMode.FILE_TRANSFER)).render()
        assertFalse(odd, odd.contains("Dana"))
        assertEquals("USB shell cmd failed after retry ('svc usb setScreenUnlockedFunctions mtp')", SafeLine.of(SetupLines.USB_SHELL_FAILED_AFTER_RETRY, Arg.line(SafeLine.of(SetupLines.USB_CMD_SET, Arg.usbFunctions("mtp")))).render())
        assertEquals("USB shell cmd failed after retry ('svc usb setScreenUnlockedFunctions')", SafeLine.of(SetupLines.USB_SHELL_FAILED_AFTER_RETRY, Arg.line(SafeLine.of(SetupLines.USB_CMD_SET_NONE))).render())
    }

    @Test
    fun `the offline recording lines keep the old text`() {
        assertEquals("Could not arm loopback: ${LoopbackArm.NEEDS_USB_DEBUGGING}", SafeLine.of(SetupLines.OFFLINE_COULD_NOT_ARM, Arg.code(LoopbackArm.NEEDS_USB_DEBUGGING)).render())
        assertEquals("Not closing the off-Wi-Fi listener: a call is being recorded (listener open=true)", SafeLine.of(SetupLines.OFFLINE_NOT_CLOSING, Arg.flag(true)).render())
        // The two held lines are the old text for the two reasons the old code printed.
        assertEquals(
            "pending close of the off-Wi-Fi listener held: Shizuku mode (closing restarts adbd, which stops Shizuku)",
            SafeLine.of(SetupLines.OFFLINE_PENDING_HELD).render(),
        )
        assertEquals(
            "pending close of the off-Wi-Fi listener held: the mode is unreadable, treated as Shizuku (closing restarts adbd, which stops Shizuku)",
            SafeLine.of(SetupLines.OFFLINE_PENDING_HELD_UNREADABLE).render(),
        )
    }

    // ---- boot, update, extractor ----

    @Test
    fun `the boot and update lines keep the old text`() {
        assertEquals("boot alert held back: recorder not up, reason=NO_WIFI, 12s after boot (grace 45s); posted later if still down",
            SafeLine.of(SetupLines.BOOT_SVC_ALERT_HELD, Arg.code(BootDownReason.NO_WIFI), Arg.seconds(12), Arg.seconds(45)).render())
        assertEquals("ignored boot broadcast android.intent.action.QUICKBOOT_POWERON, uptime=4000s", SafeLine.of(SetupLines.BOOT_RECV_IGNORED, Arg.seconds(4000)).render())
        val plan = PostUpdateRecovery.plan(PrivilegedMode.STANDALONE, grantSurvived = false)
        val planLine = SafeLine.of(SetupLines.UPDATE_PLAN, Arg.flag(plan.healGrant), Arg.flag(plan.ensureRecorder), Arg.flag(plan.restartShizukuService), Arg.flag(plan.restartKeepAlive))
        assertEquals(plan.toString(), planLine.render())
        assertEquals(
            "App replaced (mode=STANDALONE, grant survived=false): $plan",
            SafeLine.of(SetupLines.UPDATE_APP_REPLACED, Arg.code(PrivilegedMode.STANDALONE), Arg.flag(false), Arg.line(planLine)).render(),
        )
    }

    @Test
    fun `a missing server file is told in the journal without its path`() {
        val missing = File(app.filesDir, "no/such/scrcpy-server-Dana.jar")
        assertFalse(ServerExtractor.verifyServerHash(missing))
        val journal = journal()
        assertTrue(journal, journal.contains("CV:ServerExtractor: Cannot verify: file not found"))
        // No double-journaling: SetupLog writes the debug log without the AppLogger feed, so the journal holds the line once.
        assertEquals(journal, 1, Regex("Cannot verify: file not found").findAll(journal).count())
        assertFalse(journal, journal.contains("Dana") || journal.contains("no/such"))
    }

    @Test
    fun `the copier process lines reach the Drive copy journal with the pid and the thread shaped`() {
        // A 7-digit pid is a phone-number shape to the report redactor unless it follows a key it exempts (`pid=`).
        val started = SafeLine.of(SetupLines.APP_COPIER_STARTED, Arg.pid(1_234_567), Arg.ourProcess("com.baba.callvault:drive"))
        assertEquals("copier process started (pid=1234567, com.baba.callvault:drive)", started.render())
        val crashed = SafeLine.of(SetupLines.APP_COPIER_CRASHED, Arg.threadName("Dana's worker"), Arg.cls(IllegalStateException("Dana 0544557278")))
        val crashText = crashed.render()
        assertTrue(crashText, crashText.startsWith("copier process crashed on thread ") && crashText.endsWith(": IllegalStateException"))
        assertFalse(crashText, crashText.contains("Dana") || crashText.contains("0544557278"))
        com.baba.callvault.system.storage.DriveCopyJournal.record(app, started, fromCopier = true)
        com.baba.callvault.system.storage.DriveCopyJournal.record(app, crashed, fromCopier = true)
        val journal = com.baba.callvault.system.storage.DriveCopyJournal.readForReport(app).orEmpty()
        assertTrue(journal, journal.contains("copier process started (pid=1234567, com.baba.callvault:drive)"))
        assertFalse(journal, journal.contains("PHONE_REDACTED") || journal.contains("Dana") || journal.contains("0544557278"))
    }

    // ---- the adb shell ----

    @Test
    fun `the shell lines keep the old text`() {
        val host = "192.168.1.77"
        assertEquals("Trying ${TraceText.scrubHosts(host)}:37001 (budget 3000ms)", SafeLine.of(SetupLines.WD_TRYING_HOST, Arg.host(host), Arg.port(37001), Arg.ms(3000)).render())
        assertEquals("Loopback arm result on :5555 = true (listener took 1234ms)", SafeLine.of(SetupLines.ARM_RESULT, Arg.port(5555), Arg.flag(true), Arg.ms(1234)).render())
        assertEquals("ADB user done: the updater (last=true)", SafeLine.of(SetupLines.ADB_USER_DONE, AdbWords.cause("the updater"), Arg.flag(true)).render())
        assertEquals(
            "Approving this Wi-Fi for Wireless debugging (alwaysAllow=true): APPROVED",
            SafeLine.of(SetupLines.APPROVING_WIFI, Arg.flag(true), AdbWords.named<com.baba.callvault.server.NetworkApproval>("APPROVED")).render(),
        )
        assertEquals(
            "Already-open adb tcp probe ran out of its 1500ms budget ([5555, 5556])",
            SafeLine.of(SetupLines.OPEN_PORT_BUDGET, Arg.ms(1500), Arg.list(listOf(5555, 5556).map { Arg.port(it) }, ListSep.COMMA)).render(),
        )
    }

    @Test
    fun `a refused grant keeps the shell's words as a skeleton, never raw`() {
        val output = "java.lang.SecurityException: Neither user 2000 nor current process has android.permission.GRANT_RUNTIME_PERMISSIONS. Dana 0544557278"
        val text = SafeLine.of(SetupLines.GRANT_SAID_NOTHING, Arg.skeleton(output.trim().take(200))).render()
        assertFalse(text, text.contains("Dana") || text.contains("0544557278"))
    }

    @Test
    fun `a connect lock held by a thread with a private name prints the shaped name`() {
        val text = SafeLine.of(SetupLines.CONNECT_BUSY, Arg.line(SafeLine.of(SetupLines.CONNECT_WHAT_ENSURE)), Arg.ms(5000), Arg.threadName("Dana's phone worker")).render()
        assertFalse(text, text.contains("Dana"))
        assertTrue(text, text.startsWith("ensureConnected: another connect still holds the ADB connect lock after 5000ms (held by "))
    }

    // ---- the screens ----

    @Test
    fun `the setup screen line is written once, in the journal, with typed facts`() {
        SetupSnapshot.record(app, "Permissions")
        val lines = journal().lines().filter { it.contains("CV:SetupScreen: Setup screen shown: Permissions | mode=") }
        assertEquals(journal(), 1, lines.size)
        // Every fact is a typed word or a "?"; the ROM is the phone's own Build display and id, and the Android line is the API level only.
        assertTrue(lines.single(), Regex("""Setup screen shown: Permissions \| mode=\S+ \| adb_wifi_enabled=\S+ \(-1 = key absent\) \| wifi=\S+ \| rom=\S.* \(\S+\) Android API \d+ \| shizuku: installed=\S+ running=\S+ permission=\S+ \| recorder connected=\S+$""").containsMatchIn(lines.single()))
    }

    @Test
    fun `the open Wireless debugging line names its screen by a closed word`() {
        assertEquals(
            "Open Wireless debugging: candidate 1 of 4 (AdbWirelessSettingsActivity) failed (ActivityNotFoundException)",
            SafeLine.of(
                SetupLines.OPEN_WD_FAILED, Arg.count(1), Arg.count(4), Arg.line(SafeLine.of(SetupLines.OPEN_WD_DIRECT)),
                Arg.cls(android.content.ActivityNotFoundException()),
            ).render(),
        )
    }
}
