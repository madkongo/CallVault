/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

import com.baba.callvault.integrations.adb.AdbdState
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.integrations.adb.UsbOffSnapshot
import com.baba.callvault.integrations.adb.WifiState
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.templates.AdbLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * BabApps #484 F0c round 2 (review M1, M2, M3; design W3-G12B2 §9): exact-byte goldens for the §1.3 builders that had none,
 * the USB config and the VoIP capture path first. A value that is safe prints as before; one that is not reads as its
 * closed placeholder.
 */
class F0cGoldenR2Test {

    // --- M2: capturePath ---

    @Test
    fun `capturePath of a VoIP call prints source=voip`() {
        assertEquals(
            "capture path: VoIP (daemon startVoipRecording) mode=STANDALONE source=voip codec=opus",
            CallEndLog.capturePath("VoIP (daemon startVoipRecording)", "STANDALONE", "voip", "opus").toString(),
        )
    }

    @Test
    fun `capturePath of a daemon call prints the closed values`() {
        assertEquals(
            "capture path: daemon direct AudioRecord mode=SHIZUKU source=mic codec=aac",
            CallEndLog.capturePath("daemon direct AudioRecord", "SHIZUKU", "mic", "aac").toString(),
        )
        assertEquals(
            "capture path: handoff (resilient) mode=STANDALONE source=mic-voice-communication codec=opus",
            CallEndLog.capturePath("handoff (resilient)", "STANDALONE", "mic-voice-communication", "opus").toString(),
        )
    }

    @Test
    fun `capturePath prints question marks for unreadable values and never the text`() {
        val line = CallEndLog.capturePath("Dana Cohen", "0501234567", "Dana", "Cohen").toString()
        assertEquals("capture path: <path> mode=? source=? codec=?", line)
        assertEquals("capture path: <path> mode=? source=? codec=?", CallEndLog.capturePath("?", "?", "?", "?").toString())
    }

    // --- #164: the duration probe's two lines (what timedProbe writes), exact bytes ---

    private enum class ProbeSample { carrier, VoIP }

    @Test
    fun `the duration probe lines print their exact bytes, with the stamp and direction and never the name`() {
        val name = "20260101_120000.000+0200_in_Dana Cohen.ogg"
        val start = CallEndLog.probeStart(Arg.code(ProbeSample.carrier), name).toString()
        val end = CallEndLog.probeEnd(Arg.code(ProbeSample.VoIP), name, 12L, 5_000L).toString()
        assertEquals("end-of-call duration probe start (carrier): stamp=20260101120000000.ogg dir=in", start)
        assertEquals("end-of-call duration probe end (VoIP): stamp=20260101120000000.ogg dir=in elapsed=12ms result=5000ms", end)
        assertFalse(start + end, (start + end).contains("Dana") || (start + end).contains("Cohen"))
    }

    // --- M1: sys.usb.config ---

    private fun config(value: String) = SafeLine.of(AdbLines.SYSTEM_PROPERTY, Arg.usbFunctions(value)).toString()

    @Test
    fun `usb functions keep every known name, adb among them`() {
        assertEquals("mtp,adb", config("mtp,adb"))
        assertEquals("mtp,adb,acm", config("mtp,adb,acm"))
        assertEquals("none", config("none"))
        assertEquals("mtp,adb,conn_gadget,ffs", config("mtp,adb,conn_gadget,ffs"))
    }

    @Test
    fun `an unknown usb function reads as other with its length and never hides adb`() {
        val line = config("mtp,Dana,adb")
        assertEquals("mtp,<other:4>,adb", line)
        assertFalse(line.contains("Dana"))
        assertEquals("<other:12>,adb", config("vendor_magic,adb"))
    }

    @Test
    fun `the timeline state line and the death line show which usb functions are present`() {
        val facts = TransportTimeline.Facts(
            recorderAlive = true, adbd = SafeLine.of(AdbLines.ADBD_DESCRIBED, Arg.code(AdbdState.RUNNING), Arg.svcState("running")),
            usb = "ON", usbShell = "on", wirelessDebugging = false, wifi = "CONNECTED", offlinePortArmed = false, screen = "on", locked = false,
            chargeOnlyAdb = "absent", powerSave = false, batteryExempt = true, backgroundRestricted = false, bucketRestricted = false,
            usbConfig = SafeLine.of(AdbLines.SYSTEM_PROPERTY, Arg.usbFunctions("mtp,adb,acm")),
            usbState = SafeLine.of(AdbLines.SYSTEM_PROPERTY, Arg.usbFunctions("mtp,adb,Dana")),
        )
        assertEquals(
            "recorder=alive adbd=RUNNING(raw=running) usb=ON(shell:on) wd=off wifi=CONNECTED offlinePort=none screen=on chargeOnlyAdb=absent " +
                "batterySaver=off batteryOpt=exempt bgRestricted=no bucket=ok sys.usb.config=mtp,adb,acm sys.usb.state=mtp,adb,<other:4>",
            TransportTimeline.render(facts).toString(),
        )
        assertEquals(
            "recorder died: init.svc.adbd=STOPPED(raw=stopped) sys.usb.config=mtp,adb,acm sys.usb.state=(unreadable)",
            TransportTimeline.deathLine(
                SafeLine.of(AdbLines.ADBD_DESCRIBED, Arg.code(AdbdState.STOPPED), Arg.svcState("stopped")),
                facts.usbConfig, SafeLine.of(AdbLines.UNREADABLE),
            ).toString(),
        )
    }

    // --- M3: the other timeline and snapshot builders ---

    @Test
    fun `the timeline snapshot line carries its reason and the state line`() {
        val state = SafeLine.of(AdbLines.UNREADABLE)
        assertEquals(
            "state (tick): (unreadable)",
            SafeLine.of(AdbLines.TIMELINE_SNAPSHOT, Arg.line(SafeLine.of(AdbLines.SNAPSHOT_WHY_TICK)), Arg.line(state)).toString(),
        )
        assertEquals(
            "state (<other>): (unreadable)",
            SafeLine.of(AdbLines.TIMELINE_SNAPSHOT, Arg.line(SafeLine.of(AdbLines.WORD_OTHER)), Arg.line(state)).toString(),
        )
    }

    @Test
    fun `the usb-off snapshot line is exact`() {
        assertEquals(
            "screen=on locked=false power=usb usb=[connected,configured,mtp,adb] wifi=CONNECTED allow_charging_adb=absent",
            UsbOffSnapshot(true, false, "usb", "connected,configured,mtp,adb", WifiState.CONNECTED, null).toString(),
        )
        assertEquals(
            "screen=off locked=true power=battery usb=[?] wifi=UNKNOWN allow_charging_adb=1",
            UsbOffSnapshot(false, true, "battery", "?", WifiState.UNKNOWN, 1).toString(),
        )
        assertEquals(
            "screen=on locked=false power=<other> usb=[connected,<other:4>] wifi=NOT_CONNECTED allow_charging_adb=absent",
            UsbOffSnapshot(true, false, "Dana", "connected,Dana", WifiState.NOT_CONNECTED, null).toString(),
        )
    }
}
