/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.DeadObjectException
import android.os.IBinder
import com.baba.callvault.server.encoder.FinishLine
import com.baba.callvault.services.recording.RecorderFinish
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.SafeWire
import com.baba.callvault.utils.safelog.templates.RecorderLines
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G12-B2 W (BabApps #484, design W3-G12B2 §5.2 rule 3, §5.3, §9 W): the recorder's answer is read at ONE choke point.
 * Machine lines keep their exact bytes; a free-text field is trusted only from a host whose APK is ours; an old recorder's
 * plain text still works. Leak samples: Dana, Cohen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecorderDiagnosticsTest {

    private val ours = "/data/app/~~a1/com.baba.callvault-b2/base.apk"
    private val binder = mockk<IBinder>(relaxed = true)

    private fun host(answer: String?, apk: () -> String? = { ours }) = mockk<IRecorderService>(relaxed = true) {
        every { asBinder() } returns binder
        every { captureDiagnostics() } returns answer
        every { hostApkPath() } answers { apk() }
    }

    private val finish = FinishLine.line(7, FinishLine.State.FINALISED, true, true)
    private val levels = CaptureLevels(2, 5000, 1200, 800, 0, 300).line()
    private val machine = listOf("route: direct", finish, levels).joinToString("\n") + CaptureRecoveryLog.MARKER + "sink=normal; shellApp=idle"

    private fun failure(): String =
        SafeWire.encode(SafeLine.of(RecorderLines.VOIP_START_FAILED, Arg.failure(IllegalStateException("Dana"))))

    @Before
    fun cleanCache() = RecorderDiagnostics.forgetTrustForTest()

    @Test
    fun machine_lines_keep_their_exact_bytes_and_never_ask_the_host_for_its_apk() {
        val service = host(machine)
        val read = RecorderDiagnostics.read(service, ours)!!
        assertEquals(machine, read.plain)
        assertTrue(read.lines.isEmpty())
        verify(exactly = 0) { service.hostApkPath() }
    }

    @Test
    fun every_parser_reads_the_same_from_plain_as_from_the_raw_answer() {
        val raw = listOf("route: direct", finish, levels).joinToString("\n") + CaptureRecoveryLog.MARKER + "sink=normal; shellApp=idle"
        val plain = RecorderDiagnostics.read(host(raw), ours)!!.plain
        assertEquals(FinishLine.parse(raw), FinishLine.parse(plain))
        assertEquals(RecorderFinish.atRelease(raw, 7L), RecorderFinish.atRelease(plain, 7L))
        assertEquals(RecorderFinish.startedId(raw), RecorderFinish.startedId(plain))
        assertEquals(CaptureLevels.parse(raw), CaptureLevels.parse(plain))
        assertEquals(CaptureLevels.strip(raw), CaptureLevels.strip(plain))
        assertEquals(CaptureRecoveryLog.split(raw), CaptureRecoveryLog.split(plain))
        assertEquals(CaptureRecoveryLog.callEndLine(raw), CaptureRecoveryLog.callEndLine(plain))
        assertNotNull(CaptureLevels.parse(plain))
    }

    @Test
    fun an_old_recorders_plain_text_works_and_a_null_answer_stays_null() {
        val old = "VoIP capture did not start: IllegalStateException at X.y:12"
        assertEquals(old, RecorderDiagnostics.read(host(old), ours)!!.plain)
        assertEquals("", RecorderDiagnostics.read(host(""), ours)!!.plain)
        assertNull(RecorderDiagnostics.read(host(null), ours))
    }

    @Test
    fun a_dead_recorder_still_throws_so_the_callers_keep_their_dead_object_rule() {
        val service = mockk<IRecorderService>(relaxed = true) { every { captureDiagnostics() } throws DeadObjectException() }
        try {
            RecorderDiagnostics.read(service, ours)
            fail("must propagate")
        } catch (_: DeadObjectException) {
        }
    }

    @Test
    fun a_field_from_a_host_running_our_apk_is_decoded_and_the_prefix_parser_still_works() {
        val raw = "VoIP capture did not start: " + failure() + CaptureRecoveryLog.MARKER + "sink=normal"
        val read = RecorderDiagnostics.read(host(raw), ours)!!
        assertFalse(read.plain, read.plain.contains('\u0001'))
        assertEquals("IllegalStateException", VoipStartFailure.reasonOf(CaptureRecoveryLog.split(read.plain).first)!!.substringBefore(" ("))
        assertEquals(1, read.lines.size)
        assertEquals(RecorderLines.VOIP_START_FAILED, read.lines[0].template)
        assertFalse(read.plain, read.plain.contains("Dana"))
        assertEquals("sink=normal", CaptureRecoveryLog.split(read.plain).second)
    }

    @Test
    fun a_host_from_another_apk_is_never_trusted_its_field_becomes_a_skeleton() {
        val service = host("VoIP capture did not start: " + failure(), apk = { "/data/app/~~zz/com.baba.callvault-old/base.apk" })
        val read = RecorderDiagnostics.read(service, ours)!!
        assertFalse(read.plain, read.plain.any { it < ' ' && it != '\n' })
        assertTrue(read.plain, read.plain.startsWith("VoIP capture did not start: "))
        assertEquals(RecorderLines.UNTRUSTED_TEXT, read.lines.single().template)
    }

    @Test
    fun a_host_too_old_to_say_or_a_missing_install_path_is_untrusted() {
        val raw = "x " + failure()
        assertEquals(RecorderLines.UNTRUSTED_TEXT, RecorderDiagnostics.read(host(raw) .also { every { it.hostApkPath() } returns null }, ours)!!.lines.single().template)
        RecorderDiagnostics.forgetTrustForTest()
        assertEquals(RecorderLines.UNTRUSTED_TEXT, RecorderDiagnostics.read(host(raw), null)!!.lines.single().template)
    }

    @Test
    fun a_host_that_cannot_answer_is_untrusted_for_that_read_and_asked_again_next_time() {
        var up = false
        val service = host("x " + failure(), apk = { if (up) ours else throw DeadObjectException() })
        assertEquals(RecorderLines.UNTRUSTED_TEXT, RecorderDiagnostics.read(service, ours)!!.lines.single().template)
        up = true
        assertEquals(RecorderLines.VOIP_START_FAILED, RecorderDiagnostics.read(service, ours)!!.lines.single().template)
    }

    @Test
    fun the_apk_match_is_asked_once_per_binder_and_dropped_on_a_new_one() {
        val service = host("x " + failure())
        repeat(3) { RecorderDiagnostics.read(service, ours) }
        verify(exactly = 1) { service.hostApkPath() }
        val other = mockk<IRecorderService>(relaxed = true) {
            every { asBinder() } returns mockk<IBinder>(relaxed = true)
            every { captureDiagnostics() } returns "x " + failure()
            every { hostApkPath() } returns "/stale"
        }
        assertEquals(RecorderLines.UNTRUSTED_TEXT, RecorderDiagnostics.read(other, ours)!!.lines.single().template)
    }

    @Test
    fun a_forged_or_unclosed_field_never_reaches_plain_as_control_text() {
        val field = SafeWire.encode(SafeLine.of(RecorderLines.UNTRUSTED_TEXT, Arg.skeleton("Dana Cohen")))
        val forged = "a " + field.replace("UNTRUSTED_TEXT", "NOPE") + " b"
        val unclosed = "a " + field.dropLast(1)
        for (raw in listOf(forged, unclosed)) {
            val plain = RecorderDiagnostics.read(host(raw), ours)!!.plain
            assertTrue(plain, plain.none { it < ' ' && it != '\n' })
            assertTrue(plain, plain.startsWith("a "))
        }
        assertSame(RecorderLines.UNTRUSTED_TEXT, RecorderDiagnostics.plainOf(forged, trusted = true).lines.single().template)
    }

    @Test
    fun a_recording_name_in_a_field_is_cut_to_its_safe_form() {
        val raw = SafeWire.encode(SafeLine.of(RecorderLines.UNTRUSTED_TEXT, Arg.recording("20261128_120000.000+0200_in_Dana Cohen.ogg")))
        val plain = RecorderDiagnostics.plainOf(raw, trusted = true).plain
        assertFalse(plain, plain.contains("Dana"))
        assertFalse(plain, plain.contains("Cohen"))
        assertTrue(plain, plain.contains("stamp="))
    }

    @Test
    fun a_decoded_field_adds_no_line_break_so_the_line_splits_do_not_change() {
        val raw = "head\nVoIP capture did not start: " + failure() + "\nnext"
        val plain = RecorderDiagnostics.plainOf(raw, trusted = true).plain
        assertEquals(3, plain.lines().size)
        assertEquals("next", plain.lines().last())
    }
}
