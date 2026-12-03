/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.baba.callvault.BuildConfig
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.diagnostics.AlwaysOnRedactor
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * G12-B0 on the real engine (design W3-G12 §3.8 and §8 B0-1; run by the coordinator on cv-a16). The JVM tests run the JDK
 * regex engine and the JDK's Unicode tables; this runs Android's ICU, which is where the 2026-11-26 look-behind crash
 * and the Unicode-digit behaviour live. Every must-redact sample goes through the four always-on sinks and the export
 * target; every must-survive sample comes out unchanged; the timed adversarial inputs must stay linear.
 */
@RunWith(AndroidJUnit4::class)
class RedactionDeviceTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val app = BuildConfig.APPLICATION_ID

    @After
    fun clearHook() {
        Redaction.faultHook = null
    }

    private fun always(s: String) = Redaction.clean(s, Redaction.Target.ALWAYS_ON)
    private fun export(s: String) = Redaction.clean(s, Redaction.Target.EXPORT, "0123456789abcdef0123456789abcdef")

    private val number = "0544557278"

    /** The sinks take only a [SafeLine] now (#484); foreign text enters as a skeleton argument, the way SafeWire carries untrusted text. */
    private fun typed(line: String) = SafeLine.of(RecorderLines.UNTRUSTED_TEXT, Arg.skeleton(line))

    /** (line, a private fragment that may not survive). */
    private val mustRedact = listOf(
        "call from ０５４－４５５－７２７８" to "455",
        "call from ⓪⑤④-④⑤⑤-⑦②⑦⑧" to "455",
        "call from ٠٥٤-٤٥٥-٧٢٧٨" to "٤٥٥",
        "call from ۰۵۴-۴۵۵-۷۲۷۸" to "۴۵۵",
        "call from 𝟎𝟓𝟒-𝟒𝟓𝟓-𝟕𝟐𝟕𝟖" to "𝟒𝟓𝟓",
        "call from +972 54-455-7278" to "455",
        "call from 054 – 455 7278" to "455",
        "call from 054/455/7278" to "455",
        "call from 054_4557278" to "4557278",
        "call from +972 (0)54 455 7278" to "455",
        "call from 054‏-455-7278" to "455",
        "call from 054‍4557278" to "4557278",
        "call from 054­455­7278" to "7278",
        "call from 054 455 7278" to "7278",
        "call from 054　455　7278" to "7278",
        "iccid 8997201234567890123" to "89972012345",
        "imei 356938035643809" to "35693803",
        "card 4111 1111 1111 1111" to "4111 1111",
        "bssid aa:bb:cc:dd:ee:ff" to "aa:bb",
        "host Kfir.local" to "Kfir",
        "host http://Kfir.local:5555" to "Kfir",
        "host קפיר.local" to "קפיר",
        "svc adb-R58M123ABCD-AbCdEf._adb-tls-connect._tcp" to "R58M123ABCD",
        "open primary:Calls/Sara Cohen.ogg" to "Sara",
        "open /mnt/media_rw/1A2B-3C4D/Sara Cohen/x.ogg" to "Cohen",
        "open /data/media/0/Recordings/Sara Cohen.ogg" to "Sara",
        "open (/storage/emulated/0/Calls (old)/Sara Cohen.ogg)" to "Cohen",
        "id 0123456789abcdef0123456789abcdef" to "0123456789abcdef",
        "pk:0544557278123456" to "4557278",
        "k:0544557278123456789" to "4557278",
        "[C:0544557278]" to "4557278",
    )

    private val mustSurvive = listOf(
        "11-27 14:05:33.123  4242  4300 I Tag: hello", "2026-11-27 14:05:33.123 folder: ok", "ROM 16.0.9.400", "pid 4242",
        "127.0.0.1", "callAt=1732700000000", "size=1234567 bytes", "BuildId: 0123456789abcdef0123456789abcdef01234567",
        "k:0123456789abcdef", "/data/user/0/$app/files/models/", "stamp=20260825130207420.ogg", "pids: 4242, 4300, 4301",
        "uids: 10123, 10124, 10125, 10126", "[C:ab12]", "com.android.internal.os.ZygoteInit",
        "at com.android.internal.telephony.Phone.call(Phone.java:1)",
    )

    @Test
    fun everyPrivateSampleIsRedactedOnIcu() {
        mustRedact.forEach { (line, secret) ->
            listOf(always(line), export(line), AlwaysOnRedactor.clean(line), AppLogger.redactForReport(line)).forEach { out ->
                assertFalse("'$secret' survived: $line -> $out", out.contains(secret))
            }
        }
    }

    @Test
    fun everyPrivateSampleIsRedactedInTheRealSinks() {
        val file = File(context.filesDir, "usb_debugging_events.txt")
        mustRedact.forEach { (line, secret) ->
            file.delete()
            UsbDebuggingEvents.record(context, typed(line))
            TransportTimeline.event(context, typed(line))
            CallEndLog.record(context, typed(line))
            val stored = UsbDebuggingEvents.readForReport(context).orEmpty()
            assertFalse("'$secret' stored: $stored", stored.contains(secret))
        }
        file.delete()
        SetupJournal.init(context)
        SetupJournal.clear()
        mustRedact.forEach { (line, _) -> SetupJournal.write(SetupTag.SETUP_REPORT, 'I', typed(line)) }
        val journal = SetupJournal.readForReport().orEmpty()
        mustRedact.forEach { (_, secret) -> assertFalse("'$secret' in the setup journal", journal.contains(secret)) }
        SetupJournal.clear()
    }

    @Test
    fun everyOwnValueSurvivesOnIcu() {
        mustSurvive.forEach { line ->
            assertEquals(line, always(line))
            assertEquals(line, export(line))
        }
    }

    @Test
    fun cleaningTwiceChangesNothing() {
        (mustRedact.map { it.first } + mustSurvive).forEach { line ->
            assertEquals(line, always(always(line)), always(line))
            assertEquals(line, export(export(line)), export(line))
        }
    }

    @Test
    fun aForcedErrorWithholdsTheLine() {
        Redaction.faultHook = { _, _ -> throw IllegalStateException() }
        assertEquals("[line withheld: redactor error IllegalStateException] keys=size,<key>", always("size=12 Dana=$number"))
    }

    @Test
    fun aNumberStraddlingTheCutLeavesNothing() {
        val out = always("w ".repeat(1018) + "$number tail")
        assertFalse(out, out.contains("054"))
        assertTrue(out, out.endsWith(Redaction.CUT_SUFFIX))
    }

    /** Each adversarial input through the full clean, under 50 ms; and the matching stage linear from 2 KB to 8 KB. */
    @Test
    fun adversarialInputsAreLinear() {
        val units = listOf("0-", "0 ", "a.", "primary:", "a1", "+972 (0)", "aa:", "x.local.", "k:0", "stamp=2")
        units.forEach { unit ->
            val twoKb = build(unit, 2 * 1024)
            val full = medianNanos { always(twoKb) } / 1_000_000.0
            Log.i(TAG, "full clean of 2 KB of '$unit': $full ms")
            assertTrue("'$unit' took $full ms", full < 50.0)
            val times = listOf(2 * 1024, 4 * 1024, 8 * 1024).map { size ->
                medianNanos { Redaction.matchStage(build(unit, size), Redaction.Target.EXPORT, "salt") }
            }
            Log.i(TAG, "scaling '$unit': ${times.joinToString { "${it / 1000} us" }}")
            times.zipWithNext().forEach { (a, b) -> assertTrue("'$unit' $a ns then $b ns", b <= a * 2.5 + 200_000) }
        }
    }

    private fun build(unit: String, size: Int) = buildString { while (length < size) append(unit) }.take(size)

    private fun medianNanos(block: () -> Unit): Long {
        repeat(3) { block() }
        return (1..5).map { val t = System.nanoTime(); block(); System.nanoTime() - t }.sorted()[2]
    }

    private companion object {
        const val TAG = "CV:RedactionDeviceTest"
    }
}
