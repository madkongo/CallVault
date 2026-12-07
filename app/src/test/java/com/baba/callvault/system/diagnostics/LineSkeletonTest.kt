/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import com.baba.callvault.utils.Redaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B (design W3-G12 §3.9, review R2-H1, security R3-4, coordinator decisions): a system line no template knows keeps its
 * shape, its framework words (matched case-sensitively) and its trusted numbers; every other word is a placeholder.
 *
 * A SMALL TEST VOCABULARY stands in for `res/raw/framework_vocabulary.txt` until the coordinator has looked at the real one
 * (brief correction 6). Its words are lower-case framework words plus `A2DP`, as AOSP logs them.
 */
class LineSkeletonTest {

    private val vocabulary = setOf(
        "connected", "profile", "A2DP", "status", "startRecording", "failed", "posted", "notification", "for", "will",
        "connect", "to", "network", "pid", "uid", "ms", "size", "took", "opened", "file", "start", "stop", "Process", "has", "died",
    )
    private val skeleton = LineSkeleton(vocabulary, setOf("com.baba.callvault", "android", "com.android.shell", "com.whatsapp"))
    private val clean: (String) -> String = { Redaction.clean(it, Redaction.Target.EXPORT, "0123456789abcdef") }
    private fun sk(tag: String, msg: String) = skeleton.of(tag, clean(msg))

    @Test
    fun theDesignsExample() {
        assertEquals("<word> <word> connected, profile A2DP", sk("BluetoothHeadset", "John's AirPods connected, profile A2DP"))
    }

    @Test
    fun privateWordsBecomePlaceholdersWherever() {
        val cases = listOf(
            "NotificationService" to "posted notification for \"Call with Sara\" from WhatsApp",
            "BluetoothAdapter" to "connected to גלקסי של דנה",
            "WifiService" to "will connect to network Linksys12345 (MyHomeWiFi)",
            "AudioFlinger" to "opened file 'Dana Cohen 2026.ogg'",
            "Foo" to "status ok דנה connected مرحبا",
        )
        for ((tag, msg) in cases) {
            val out = sk(tag, msg)
            listOf("Sara", "WhatsApp", "גלקסי", "דנה", "Linksys", "12345", "MyHomeWiFi", "Dana", "Cohen", "مرحبا").forEach {
                assertFalse("$tag kept '$it': $out", out.contains(it))
            }
        }
        assertEquals("will connect to network <word> (<word>)", sk("WifiService", "will connect to network Linksys12345 (MyHomeWiFi)"))
        assertEquals("opened file <word>", sk("AudioFlinger", "opened file 'Dana Cohen 2026.ogg'"))
    }

    @Test
    fun aSmallStatusCodeIsKeptButNotInAPhoneTag() {
        assertEquals("startRecording failed status <code:-38>", sk("AudioRecord", "startRecording failed status -38"))
        assertEquals("startRecording failed status <num>", sk("Telephony", "startRecording failed status -38"))
    }

    @Test
    fun capitalisedNamesAreNotTheLowerCaseVocabularyWord() {
        // `will` is a framework word; `Will` (a name) is not admitted by it: case-sensitive.
        assertEquals("<word> <word> connected", sk("BluetoothHeadset", "Will Grace connected"))
    }

    @Test
    fun numbersAreKeptOnlyAfterTrustedKeysAndShort() {
        val out = sk("ActivityManager", "pid=4242 uid=10234 took 12ms size: 1234 count 77")
        // `12ms` is letters and digits in one token: one <word>, never a number split from its name.
        assertTrue(out, out.startsWith("pid=4242 uid=10234 took <word> size: 1234"))
        assertTrue(out, out.endsWith("<num>"))
        assertEquals("pid=<num>", skeleton.of("ActivityManager", "pid=1234567890"))
    }

    @Test
    fun packagesHexAndPlaceholders() {
        assertEquals("start <pkg> pid=42", sk("ActivityManager", "start com.secret.dating pid=42"))
        assertEquals("start com.whatsapp pid=42", sk("ActivityManager", "start com.whatsapp pid=42"))
        assertEquals("start <hex> <hex>", skeleton.of("libc", "start 0x7f1a2b deadbeef12"))
        // A placeholder the redactor wrote is kept as it is.
        assertTrue(sk("AudioFlinger", "opened /storage/emulated/0/Recordings/x.ogg").contains("[path]"))
    }

    @Test
    fun familiesAreGroupedWithACountAndTheFirstAndLastTime() {
        val lines = listOf(
            "11-28 14:05:01.000  1000  1200  1201 I AudioFlinger: John's AirPods connected, profile A2DP",
            "11-28 14:06:00.000  1000  1200  1201 I AudioFlinger: Sara's Buds connected, profile A2DP",
            "11-28 14:07:44.000  1000  1200  1202 I AudioFlinger: Dana's Pods connected, profile A2DP",
            "11-28 14:08:00.000  10099  6000  6001 I SecretChatApp: Dana's Pods connected",
        )
        val out = SystemLineRender(skeleton, clean, appUid = 10234, ourPids = emptySet()).render(lines)
        assertEquals(2, out.lines.size)
        assertEquals("11-28 14:05:01.000  1200  1201 I AudioFlinger: <word> <word> connected, profile A2DP ×3, 14:05:01-14:07:44", out.lines.first())
        // A tag outside the lists is never printed; it is counted as other.
        assertEquals("11-28 14:08:00.000  6000  6001 I [tag]: <word> <word> connected", out.lines.last())
        assertTrue(out.header, out.header.startsWith("skeletons: 4 lines in 2 families; per tag: AudioFlinger: 3, other: 1"))
    }

    private fun af(time: String, msg: String) = "11-28 $time.000  1000  1200  1201 I AudioFlinger: $msg"
    private fun render(vararg l: String) = SystemLineRender(skeleton, clean, appUid = 10234, ourPids = emptySet()).render(l.toList()).lines

    @Test
    fun onlyConsecutiveRepeatsAreGroupedSoTheOrderOfEventsSurvives() {
        val a = "x connected, profile A2DP"
        val b = "x status"
        val out = render(af("14:00:01", a), af("14:00:02", b), af("14:00:03", a), af("14:00:04", b))
        assertEquals(4, out.size)
        assertTrue(out[0], out[0].endsWith("connected, profile A2DP"))
        assertTrue(out[1], out[1].endsWith("status"))
        assertTrue(out[2], out[2].endsWith("connected, profile A2DP"))
        assertTrue(out[3], out[3].endsWith("status"))
        assertTrue(out[2], out[2].contains("14:00:03"))
    }

    @Test
    fun aRunOfRepeatsThenAnotherLineKeepsCountAndTimeRange() {
        val out = render(
            af("14:00:01", "x connected, profile A2DP"), af("14:00:05", "y connected, profile A2DP"), af("14:00:09", "x status"),
        )
        assertEquals(2, out.size)
        assertTrue(out[0], out[0].endsWith("connected, profile A2DP ×2, 14:00:01-14:00:05"))
        assertTrue(out[1], out[1].endsWith("status"))
    }

    @Test
    fun aTokeniserErrorWithholdsTheLineAndCountsIt() {
        val broken = object : LineShaper { override fun of(tag: String, message: String): String = error("boom") }
        val out = SystemLineRender(broken, clean, 10234, emptySet())
            .render(listOf("11-28 14:05:01.000  1000  1200  1201 I AudioFlinger: something odd"))
        assertEquals("11-28 14:05:01.000  1200  1201 I AudioFlinger: ${LineSkeleton.WITHHELD}", out.lines.single())
        assertTrue(out.header, out.header.contains("withheld (skeleton error): 1"))
    }

    /** Round 1b: the same rules on the REAL bundled vocabulary. */
    @Test
    fun theRealVocabularyKeepsFrameworkWordsAndDropsNames() {
        val file = java.io.File(com.baba.callvault.guards.GuardKit.moduleDir, "src/main/res/raw/framework_vocabulary.txt")
        val real = LineSkeleton(FrameworkVocabulary.parse(file.readLines().asSequence()), ReportPackages.kept("com.baba.callvault"))
        assertEquals("<word> <word> connected, profile A2DP", real.of("BluetoothHeadset", clean("John's AirPods connected, profile A2DP")))
        assertEquals("startRecording failed status <code:-38>", real.of("AudioRecord", clean("startRecording failed status -38")))
        val names = real.of("NotificationService", clean("Will Grace Dana Sara WhatsApp שלום Linksys12345"))
        assertEquals("<word> <word> <word> <word> <word> <word> <word>", names)
    }

    /** Round 2 (security M1): no fancy-Unicode form of a name survives the skeleton itself, before or without NFKC. */
    @Test
    fun everyNonAsciiFormIsAWord() {
        val forms = listOf(
            "\uD835\uDCD9\uD835\uDCF8\uD835\uDCF1\uD835\uDCF7", // 𝓙𝓸𝓱𝓷, mathematical script (supplementary plane)
            "\u24BF\u24DE\u24D7\u24DD", // Ⓙⓞⓗⓝ, enclosed (So)
            "\uFF2A\uFF4F\uFF48\uFF4E", // Ｊｏｈｎ, fullwidth
            "\u0938\u093E\u0930\u093E", // सारा, Devanagari with vowel signs (Mc)
            "\u05D3\u05E0\u05D4", // דנה
            "\u062F\u0627\u0646\u0627", // دانا
            "\uD840\uDC00", // a CJK Extension B character
        )
        for (f in forms) {
            assertEquals(f, "<word> connected", skeleton.of("BluetoothHeadset", "$f connected"))
            assertEquals(f, "<word> connected", skeleton.of("BluetoothHeadset", clean("$f connected")))
        }
        // A mark joins its word; a non-ASCII word next to ASCII punctuation keeps the punctuation only.
        assertEquals("(<word>), connected", skeleton.of("X", "(\u0938\u093E\u0930\u093E), connected"))
    }

    /** Review L1: a run of openers with no closer stays linear (bounded search). */
    @Test
    fun manyOpenersAreCheap() {
        val out = skeleton.of("AudioFlinger", "[".repeat(2_000) + "<".repeat(2_000))
        assertEquals(4_000, out.length)
    }
}
