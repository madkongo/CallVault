package com.baba.callvault.utils.safelog

import com.baba.callvault.utils.safelog.templates.RecorderLines
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B2 F0a (BabApps #484, design W3-G12B2 §10): the design's leak samples, each through its factory and a rendered
 * line and the wire. None of Dana, Cohen, Levi, 192.168, bank, x-dana or 501234567 may appear; the useful values must
 * (`stamp=`, `errno 28 ENOSPC`, `<ip:private>`, `pkg:k:`, `<mime:`). F0a has no sink, so the real-sink runs are F0b's.
 */
class LeakSamplesTest {

    @After
    fun tearDown() {
        LogSalt.resetForTest()
        Vocabulary.resetForTest()
    }

    @Test
    fun noSampleLeaksAndTheUsefulPartsStay() {
        LogSalt.install("0123456789abcdef0123")
        val asset = java.io.File(com.baba.callvault.guards.GuardKit.moduleDir, "src/main/assets/safelog_vocabulary.txt").readBytes()
        Vocabulary.install(Vocabulary.fromAsset(asset))
        val args = listOf(
            Arg.recording("20261128_120000.000+0200_in_Dana Cohen.ogg"), Arg.recording("Dr.Cohen"),
            Arg.recording("20261128_120000.000+0200_voip-DanaBank.ogg"), Arg.recording("a.Levi"),
            Arg.failure(java.io.IOException("write failed: ENOSPC (No space left on device): /storage/emulated/0/Dana Cohen.ogg")),
            Arg.host("192.168.1.5 Dana"), Arg.host("::1%Dana"), Arg.host("192.168.1.5"), Arg.ssid("Dana's iPhone"),
            Arg.pkg("com.bank.app"), Arg.mime("audio/x-dana"), Arg.skeleton("count=501234567 from Dana Cohen"),
        )
        val line = SafeLine.of(RecorderLines.UNTRUSTED_TEXT, Arg.list(args, ListSep.SEMICOLON))
        for (text in listOf(line.render(), SafeWire.encode(line), SafeWire.decode(SafeWire.encode(line), true).render())) {
            listOf("Dana", "Cohen", "Levi", "192.168", "bank", "x-dana", "501234567").forEach { assertFalse("$it in $text", text.contains(it, ignoreCase = true)) }
        }
        val out = line.render()
        listOf("stamp=", "errno 28 ENOSPC", "<ip:private>", "pkg:k:", "<mime:").forEach { assertTrue("$it missing from $out", out.contains(it)) }
    }
}
