package com.baba.callvault.utils.safelog

import com.baba.callvault.system.diagnostics.CallEndLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B2 F0a (BabApps #484, design W3-G12B2 §1.3, §10): goldens for the pure helpers the factories rely on.
 * - RecordingName: closed lists (security H2): `Dr.Cohen`, `…_voip-DanaBank.ogg`, `a.Levi`, `…_in_Dana Cohen.ogg`.
 * - HostClass: a strict whole-string parse that never echoes (security L1): `192.168.1.5 Dana`, `::1%Dana`.
 * - FailureText: the same text as CallEndLog's describe and failureClass, which keep their own copies until a later job.
 */
class HelpersGoldenTest {

    // ---- RecordingName ----

    @Test
    fun stampOnlyExcludesCallerAndApp() {
        val name = "20261128_120000.000+0200_voip-WhatsApp_Dana.ogg"
        assertEquals("stamp=20261128120000000.ogg", Arg.recording(name, stampOnly = true).render())
        assertEquals("stamp=unknown", Arg.recording("Dana_0544557278.ogg", stampOnly = true).render())
        assertEquals(Arg.recording(name).render(), Arg.recording(name, stampOnly = false).render())
    }

    @Test
    fun recordingNamesKeepOnlyTheStampAClosedExtensionAndAClosedDirection() {
        assertEquals("stamp=20261128120000000.ogg dir=in", RecordingName.safeName("20261128_120000.000+0200_in_Dana Cohen.ogg"))
        assertEquals("stamp=20261128120000000.ogg dir=voip", RecordingName.safeName("20261128_120000.000+0200_voip-DanaBank.ogg"))
        assertEquals("stamp=20261128120000000.ogg dir=voip-WhatsApp", RecordingName.safeName("20261128_120000.000+0200_voip-WhatsApp_Dana.ogg"))
        assertEquals("?.ext", RecordingName.safeName("Dr.Cohen"))
        assertEquals("?.ext", RecordingName.safeName("a.Levi"))
        assertEquals("?", RecordingName.safeName("Dana Cohen"))
        assertEquals("stamp=20261128120000000.m4a dir=import_transcribeonly", RecordingName.safeName("20261128_120000.000+0200_import_transcribeonly_x.M4A"))
        assertEquals("stamp=20261128120000000.ext dir=out", RecordingName.safeName("20261128_120000.000+0200_out_Dana.Levi"))
    }

    @Test
    fun recordingNamesMatchCallEndLogWhereItsOutputWasAlreadyClosed() {
        for (n in listOf("20261128_120000.000+0200_in_x.ogg", "20261128_120000.000-0500_out_y.m4a", "x.ogg", "20261128_120000.000+0200.opus")) {
            assertEquals(n, CallEndLog.safeName(n), RecordingName.safeName(n))
        }
    }

    @Test
    fun everyRecordingNameOutputIsInTheGrammarAndHoldsNoName() {
        val samples = listOf("20261128_120000.000+0200_in_Dana Cohen.ogg", "Dr.Cohen", "a.Levi", "20261128_120000.000+0200_voip-DanaBank.ogg", "", "...", "_voip-")
        for (s in samples) {
            val out = RecordingName.safeName(s)
            assertTrue(out, RecordingName.isOutput(out))
            listOf("Dana", "Cohen", "Levi", "Bank").forEach { assertFalse("$it in $out", out.contains(it)) }
        }
        assertFalse(RecordingName.isOutput("?.Cohen"))
        assertFalse(RecordingName.isOutput("stamp=20261128120000000.ogg dir=voip-Dana"))
        assertFalse(RecordingName.isOutput("? dir=in"))
    }

    // ---- HostClass ----

    @Test
    fun hostsAreTheirClassOnly() {
        val golden = mapOf(
            "192.168.1.5" to "<ip:private>", "10.0.0.1" to "<ip:private>", "172.16.4.4" to "<ip:private>", "172.32.0.1" to "<ip:public>",
            "100.64.0.1" to "<ip:cgnat>", "169.254.3.3" to "<ip:linklocal>", "8.8.8.8" to "<ip:public>", "127.0.0.1" to "127.0.0.1",
            "127.0.0.2" to "<ip:loopback>", "0.0.0.0" to "0.0.0.0", "::1" to "::1", "::1%Dana" to "<ip:loopback>",
            "fe80::1%wlan0" to "<ip:linklocal>", "fd12::3" to "<ip:private>", "2001:db8::1" to "<ip:public>",
            "::ffff:192.168.1.1" to "<ip:private>", "1:2:3:4:5:6:7:8" to "<ip:public>",
            "192.168.1.5 Dana" to "<host>", "1.2.3.4:5555" to "<host>", "256.1.1.1" to "<host>", "1.2.3" to "<host>",
            "dana-laptop.local" to "<host>", "" to "<host>", "::" to "<host>", "1::2::3" to "<host>", "12345::1" to "<host>",
            "fe80::1%Dana Cohen" to "<host>", "a".repeat(500) to "<host>", "1:2:3:4:5:6:7:8:9" to "<host>",
        )
        for ((input, want) in golden) assertEquals(input, want, HostClass.of(input))
    }

    @Test
    fun aHostNeverEchoesItsInput() {
        val inputs = listOf("192.168.1.5 Dana", "::1%Dana", "Dana", "x192.168.1.5", "192.168.001.005", "::ffff:Dana", "%", "::%", "1.1.1.1\n")
        for (i in inputs) assertTrue("$i -> ${HostClass.of(i)}", HostClass.of(i) in HostClass.OUTPUTS)
    }

    // ---- FailureText ----

    @Test
    fun failureTextReadsAsCallEndLogsDescribe() {
        val samples = listOf(
            java.io.IOException("open failed: ENOSPC (No space left on device) /sdcard/Dana Cohen.ogg"),
            java.io.IOException("Dana Cohen"),
            RuntimeException("wrapped", java.io.FileNotFoundException("/storage/Dana: open failed: EACCES (Permission denied)")),
            IllegalStateException("Dana Cohen 0501234567"),
            NoSuchMethodError("No virtual method foo(I)V in class Lcom/baba/callvault/X; or its super classes"),
            NoClassDefFoundError("Failed resolution of: Lcom/bank/Dana;"),
            ClassNotFoundException("Didn't find class \"android.media.Foo\" on path"),
            SecurityException("Permission Denial: Dana"),
        )
        for (t in samples) {
            assertEquals(t.toString(), CallEndLog.describe(t), FailureText.describe(t))
            assertEquals(t.toString(), CallEndLog.failureClass(t), FailureText.failureClass(t))
        }
        assertEquals("IOException (errno 28 ENOSPC)", FailureText.describe(samples[0]))
        assertEquals("NoClassDefFoundError ([name], at HelpersGoldenTest.failureTextReadsAsCallEndLogsDescribe:${samples[5].stackTrace[0].lineNumber})", FailureText.describe(samples[5]))
        for (t in samples) listOf("Dana", "Cohen", "0501234567", "/sdcard", "bank").forEach { assertFalse("$it in ${FailureText.describe(t)}", FailureText.describe(t).contains(it)) }
    }

    /** F0a r2 (security L3): a missing name is a class-name shape, so a long or digit-led tail prints `[name]`. */
    @Test
    fun aMissingNameHasAClassNameShape() {
        assertEquals("com.baba.callvault.X.foo", FailureText.missingName(NoSuchMethodError("No virtual method foo(I)V in class Lcom/baba/callvault/X;")))
        assertEquals("[name]", FailureText.missingName(ClassNotFoundException("Didn't find class \"com.baba.0501234567\"")))
        assertEquals("[name]", FailureText.missingName(ClassNotFoundException("Didn't find class \"android." + "a.".repeat(20) + "Dana\"")))
        assertEquals("[name]", FailureText.missingName(ClassNotFoundException("Didn't find class \"java." + "x".repeat(70) + "\"")))
    }

    @Test
    fun failureFactsRoundTripThroughTheWire() {
        val t = IllegalStateException("Dana")
        val facts = FailureText.facts(t)
        val back = FailureText.fromWire(FailureText.wire(facts), WireBudget())
        assertEquals(FailureText.render(facts), back?.let { FailureText.render(it) })
    }
}
