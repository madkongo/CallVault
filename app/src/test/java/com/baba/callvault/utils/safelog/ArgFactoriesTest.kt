package com.baba.callvault.utils.safelog

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * G12-B2 F0a (BabApps #484, design W3-G12B2 §1.2, §10 "every factory: its grammar, its fail-closed output and its caps").
 * Leak samples: Dana, Cohen, 501234567, com.bank.app, audio/x-dana, `Dana's iPhone`.
 */
class ArgFactoriesTest {

    @After
    fun tearDown() {
        LogSalt.resetForTest()
        Vocabulary.resetForTest()
    }

    private enum class Ours { ALPHA }

    // ---- numbers and their caps (security R2-M1) ----

    @Test
    fun unitFactoriesPrintDigitsUpToTheirCapThenBig() {
        assertEquals("360000000", Arg.ms(360_000_000L).render())
        assertEquals("<big>", Arg.ms(360_000_001L).render())
        assertEquals("<big>", Arg.ms(501_234_567_0L).render())
        assertEquals("-5", Arg.ms(-5).render())
        assertEquals("100000000000", Arg.bytes(100_000_000_000L).render())
        assertEquals("<big>", Arg.bytes(100_000_000_001L).render())
        assertEquals("<big>", Arg.bytes(972_501_234_567L).render())
        assertEquals("-1", Arg.bytes(-1).render())
        assertEquals("100000000", Arg.seconds(100_000_000L).render())
        assertEquals("<big>", Arg.seconds(100_000_001L).render())
        assertEquals("9999999", Arg.count(9_999_999).render())
        assertEquals("<big>", Arg.count(501_234_567).render())
        assertEquals("<big>", Arg.seq(10_000_000).render())
        assertEquals("4194304", Arg.pid(4_194_304).render())
        assertEquals("<big>", Arg.uid(501_234_567).render())
        assertEquals("-99999", Arg.status(-99_999).render())
        assertEquals("<big>", Arg.status(100_000).render())
    }

    @Test
    fun decimalsAreCappedRootFormattedAndAtMostThreePlaces() {
        assertEquals("1000000.0", Arg.dec(1_000_000.0, 1).render())
        assertEquals("<big>", Arg.dec(1_000_000.5, 1).render())
        assertEquals("<big>", Arg.dec(501_234_567.0, 0).render())
        assertEquals("<big>", Arg.dec(-1_000_001.0, 0).render())
        assertEquals("3.142", Arg.dec(3.14159, 9).render())
        assertEquals("3", Arg.dec(3.2, -1).render())
        assertEquals("?", Arg.dec(Double.NaN, 1).render())
        assertEquals("?", Arg.dec(Double.POSITIVE_INFINITY, 1).render())
    }

    @Test
    fun portErrnoAndEpochAreRanged() {
        assertEquals("5555", Arg.port(5555).render())
        assertEquals("?", Arg.port(65_536).render())
        assertEquals("?", Arg.port(-1).render())
        assertEquals("errno 28 ENOSPC", Arg.errno(28).render())
        assertEquals("errno 99", Arg.errno(99).render())
        assertEquals("errno ?", Arg.errno(501_234_567).render())
        assertEquals("1764316800000", Arg.epochMs(1_764_316_800_000L).render())
        assertEquals("<time>", Arg.epochMs(501_234_567L).render())
        assertEquals("<time>", Arg.epochMs(9_725_012_345_678L).render())
    }

    // ---- the phone profile's known apps (D2 round 2b) ----

    @Test
    fun pkgKeepsAKnownConflictingAppSaltedAndKnownAppOrKeyNamesIt() {
        LogSalt.resetForTest()
        LogSalt.install("0123456789abcdef0123")
        try {
            assertTrue(Arg.pkg("com.jemcik.jemrec").render(), Arg.pkg("com.jemcik.jemrec").render().startsWith("pkg:k:"))
            assertTrue(Arg.pkg("com.termux").render().startsWith("pkg:k:"))
            assertEquals("com.jemcik.jemrec", Arg.knownAppOrKey("com.jemcik.jemrec").render())
            assertEquals("com.whatsapp", Arg.knownAppOrKey("com.whatsapp").render())
            assertEquals(Arg.pkg("com.bank.app").render(), Arg.knownAppOrKey("com.bank.app").render())
            assertFalse(Arg.knownAppOrKey("Dana 0544557278").render().contains("Dana"))
        } finally {
            LogSalt.resetForTest()
        }
    }

    // ---- salted values (M3, L4) ----

    @Test
    fun idsKeysAndUnknownPackagesAreSaltedAndNeverTheValue() {
        assertEquals("<id>", Arg.id(501_234_567L).render())
        assertEquals("k:?", Arg.key("Dana's iPhone").render())
        assertEquals("<pkg>", Arg.pkg("com.bank.app").render())
        assertTrue(LogSalt.install("0123456789abcdef0123"))
        assertFalse("the salt installs once", LogSalt.install("another-salt-value"))
        assertFalse(LogSalt.install(" "))
        val id = Arg.id(501_234_567L).render()
        assertTrue(id, Regex("id:k:[0-9a-f]{16}").matches(id))
        assertFalse(id.contains("501234567"))
        val key = Arg.key("Dana's iPhone").render()
        assertTrue(key, Regex("k:[0-9a-f]{16}").matches(key))
        val pkg = Arg.pkg("com.bank.app").render()
        assertTrue(pkg, Regex("pkg:k:[0-9a-f]{16}").matches(pkg))
        for (out in listOf(id, key, pkg)) assertFalse("the salt leaked into $out", out.contains("0123456789abcdef0123"))
        assertEquals(pkg, Arg.pkg("com.bank.app").render())
    }

    @Test
    fun knownPackagesPrintAsThemselvesAndOursIsFixedInside() {
        assertEquals("com.baba.callvault", Arg.pkg("com.baba.callvault").render())
        assertEquals("com.baba.callvault.instrtest", Arg.pkg("com.baba.callvault.instrtest").render())
        assertEquals("com.whatsapp", Arg.pkg("com.whatsapp").render())
        assertEquals("android", Arg.pkg("android").render())
        assertEquals("<pkg>", Arg.pkg("com.baba.callvault.evil").render())
    }

    // ---- closed text kinds ----

    @Test
    fun closedListsPrintTheirWordOrKindAndLength() {
        assertEquals("audio/ogg", Arg.mime("audio/OGG").render())
        assertEquals("<mime:12ch>", Arg.mime("audio/x-dana").render())
        assertEquals("he", Arg.lang("he").render())
        assertEquals("<lang:4ch>", Arg.lang("Dana").render())
        assertEquals("running", Arg.svcState("running").render())
        assertEquals("(empty)", Arg.svcState("").render())
        assertEquals("<svc:4ch>", Arg.svcState("Dana").render())
        assertEquals("mtp,adb", Arg.usbFunctions("mtp,adb").render())
        assertEquals("mtp,<other:4>", Arg.usbFunctions("mtp,Dana").render())
        assertEquals("content://com.android.externalstorage.documents", Arg.uri("content://com.android.externalstorage.documents/tree/primary%3ADana").render())
        assertEquals("<uri:file>", Arg.uri("file:///sdcard/Dana Cohen.ogg").render())
        assertEquals("<uri:24ch>", Arg.uri("content://com.bank.app/x").render())
        assertEquals("[ssid]", Arg.ssid("Dana's iPhone").render())
        assertEquals("(none)", Arg.ssid(null).render())
        assertEquals("(none)", Arg.ssid("<unknown ssid>").render())
        assertEquals("true", Arg.flag(true).render())
    }

    @Test
    fun processesThreadsAndPathsKeepOnlyTheirClosedShapes() {
        assertEquals("adbd", Arg.process("/apex/com.android.adbd/bin/adbd --root_seclabel=u:r:su:s0", "shell").render())
        assertEquals("[other]", Arg.process("/data/local/tmp/dana_cohen_tool --x", "shell").render())
        assertEquals("app_process (CallVault's recorder)", Arg.process("app_process / com.baba.callvault.server.RecorderServer", "shell").render())
        assertEquals("main", Arg.threadName(Thread("main")).render())
        assertEquals("DefaultDispatcher-worker-3", Arg.threadName(Thread("DefaultDispatcher-worker-3")).render())
        assertEquals("<thread>", Arg.threadName(Thread("Dana Cohen")).render())
        assertEquals("cv-keepalive-io", Arg.threadName(Thread("cv-keepalive-io")).render())
        // F0a r2 (security L2, general L3): a closed list, and a name kept as a String takes the same check.
        assertEquals("cv-port-scan-12", Arg.threadName("cv-port-scan-12").render())
        assertEquals("cv-repair-list-3", Arg.threadName("cv-repair-list-3").render())
        assertEquals("<thread>", Arg.threadName("cv-dana-cohen").render())
        assertEquals("<thread>", Arg.threadName("cv-port-scan-dana").render())
        assertEquals("<thread>", Arg.threadName("cv-repair-danacohen-").render())
        assertEquals("<thread>", Arg.threadName("Dana Cohen").render())
        // A bounded call's worker keeps its stem and drops the slot (security r1 L2).
        assertEquals("cv-repair-size", Arg.threadName("cv-repair-size:12").render())
        assertEquals("cv-backup-check", Arg.threadName("cv-backup-check:0").render())
        assertEquals("<thread>", Arg.threadName("Dana Cohen:12").render())
        assertEquals("<thread>", Arg.threadName("publish:CALLER:42:write").render())
        assertEquals("Binder:1234_2", Arg.threadName(Thread("Binder:1234_2")).render())
        assertEquals("com.baba.callvault:recorder", Arg.ourProcess("com.baba.callvault:recorder").render())
        assertEquals("<proc>", Arg.ourProcess("com.bank.app").render())
        assertEquals("<proc>", Arg.ourProcess("com.baba.callvault:Dana Cohen").render())
        assertEquals("/data/app/~~ab12==/com.baba.callvault-Xy_9==/base.apk", Arg.apkPath("/data/app/~~ab12==/com.baba.callvault-Xy_9==/base.apk").render())
        assertEquals("<apk>", Arg.apkPath("/sdcard/Dana Cohen/base.apk").render())
    }

    @Test
    fun enumsPrintTheirNameOnlyWhenTheyAreOurs() {
        assertEquals("ALPHA", Arg.code(Ours.ALPHA).render())
        assertEquals("<enum>", Arg.code(TimeUnit.SECONDS).render())
    }

    @Test
    fun classesPrintASimpleNameOrAPlaceholder() {
        assertEquals("IllegalStateException", Arg.cls(IllegalStateException("Dana Cohen")).render())
        assertEquals("<class>", Arg.cls(object : RuntimeException("Dana") {}).render())
        assertEquals("String", Arg.cls(String::class).render())
        // A closed enum of API-31 class NAMES: no class is loaded, the line prints the simple name, the wire the full name.
        assertEquals("ForegroundServiceStartNotAllowedException", Arg.cls(NamedFailureClass.FOREGROUND_SERVICE_START_NOT_ALLOWED).render())
        assertEquals(null, NamedFailureClass.byFullName("com.vendor.Dana Cohen.ForegroundServiceStartNotAllowedException"))
    }

    @Test
    fun aFailureNeverPrintsItsMessage() {
        val enospc = java.io.IOException("write failed: ENOSPC (No space left on device) /sdcard/Dana Cohen 0501234567.ogg")
        assertEquals("IOException (errno 28 ENOSPC)", Arg.failure(enospc).render())
        val other = IllegalStateException("Dana Cohen 0501234567")
        val text = Arg.failure(other).render()
        assertTrue(text, text.startsWith("IllegalStateException (at ArgFactoriesTest.aFailureNeverPrintsItsMessage:"))
        assertFalse(text.contains("Dana"))
    }

    // ---- skeletons (M4, R2-M2) ----

    @Test
    fun aSkeletonKeepsFewDigitsAndNoNamesAndStripsControlCharacters() {
        installRealVocabulary()
        val s = Arg.skeleton("count=501234567 size=123456 pid=1234567 uid=12345678 connected Mark Bank Dana\u0001\u001F").render()
        assertFalse(s, s.contains("501234567"))
        assertFalse(s, s.contains("12345678"))
        assertTrue(s, s.contains("size=123456"))
        assertTrue(s, s.contains("pid=1234567"))
        assertTrue(s, s.contains("connected"))
        listOf("Mark", "Bank", "Dana", "\u0001", "\u001F").forEach { assertFalse("$it in $s", s.contains(it)) }
        assertEquals("count=<num>", SafeSkeleton.capDigits("count=1234567"))
        assertEquals("pid=1234567", SafeSkeleton.capDigits("pid=1234567"))
        assertEquals("tid = <num>", SafeSkeleton.capDigits("tid = 12345678"))
        assertEquals("size: 123456", SafeSkeleton.capDigits("size: 123456"))
    }

    /** M9: a line of OURS is a skeleton too (framework words plus our template words), and another app's never shows its text. */
    @Test
    fun aSystemLineIsAlwaysShaped() {
        installRealVocabulary()
        val ours = "11-28 12:00:00.000 10123  4321  4322 I CV:CallEnd: catalog write FAILED for Dana Cohen 0501234567"
        val s = Arg.systemLine(ours, appUid = 10_123, ourPids = setOf(4321)).render()
        assertTrue(s, s.startsWith("11-28 12:00:00.000  4321  4322 I CV:CallEnd: "))
        listOf("Dana", "Cohen", "0501234567").forEach { assertFalse("$it in $s", s.contains(it)) }
        val other = "11-28 12:00:00.000 10200  999  999 I BluetoothHeadset: Dana's AirPods connected to com.bank.app"
        val o = Arg.systemLine(other, appUid = 10_123, ourPids = setOf(4321)).render()
        listOf("Dana", "AirPods", "bank").forEach { assertFalse("$it in $o", o.contains(it)) }
        assertEquals("[line withheld: not a log line]", Arg.systemLine("Dana Cohen", 10_123, emptySet()).render())
    }

    @Test
    fun withoutAVocabularyEveryWordIsAPlaceholder() {
        assertEquals("<word> <word>", Arg.skeleton("connected Dana").render())
    }

    @Test
    fun aListIsCappedAndUsesAFixedSeparator() {
        val l = Arg.list(List(40) { Arg.count(it) }, ListSep.COMMA).render()
        assertTrue(l, l.endsWith(", 31, …(+8)"))
        assertEquals("1 | 2", Arg.list(listOf(Arg.count(1), Arg.count(2)), ListSep.BAR).render())
    }

    private enum class Trigger(override val logKey: String) : LogKeyed { APP_START("app-start"), BAD_KEY("Dana Cohen") }

    /** F0a r2 (general L1, L2, L4): same-bytes forms for F0b's moves. */
    @Test
    fun keyedEnumsTightSeparatorsAndRegionsKeepTodaysBytes() {
        assertEquals("app-start", Arg.code(Trigger.APP_START).render())
        assertEquals("BAD_KEY", Arg.code(Trigger.BAD_KEY).render())
        assertEquals("com.whatsapp,com.viber.voip", Arg.list(listOf(Arg.pkg("com.whatsapp"), Arg.pkg("com.viber.voip")), ListSep.COMMA_TIGHT).render())
        assertEquals("1;2", Arg.list(listOf(Arg.count(1), Arg.count(2)), ListSep.SEMICOLON_TIGHT).render())
        assertEquals("1 · 2", Arg.list(listOf(Arg.count(1), Arg.count(2)), ListSep.MIDDOT).render())
        assertEquals("IL(sim)", Arg.region("IL(sim)").render())
        assertEquals("US", Arg.region("US").render())
        assertEquals("none", Arg.region("none").render())
        assertEquals("<region:4ch>", Arg.region("Dana").render())
        assertEquals("<region:6ch>", Arg.region("ZZ(sim)".take(6)).render())
        assertEquals("<region:9ch>", Arg.region("IL(dana1)").render())
        assertTrue(ArgText.isValidOutput(ArgKind.REGION, "IL(sim)"))
        assertFalse(ArgText.isValidOutput(ArgKind.REGION, "XX"))
    }

    @Test
    fun aCallerNameNeverPrints() {
        val name = CallerName("Dana Cohen")
        assertEquals("CallerName(<hidden>)", name.toString())
        assertEquals("x CallerName(<hidden>)", "x $name")
    }

    /** Every factory's output is in its own decode grammar, so a line that leaves the recorder can come back whole. */
    @Test
    fun everyLeafOutputIsInItsKindsGrammar() {
        LogSalt.install("0123456789abcdef0123")
        val leaves = listOf(
            Arg.count(5), Arg.count(Int.MAX_VALUE), Arg.seq(3), Arg.ms(-3), Arg.ms(Long.MAX_VALUE), Arg.bytes(7), Arg.seconds(9),
            Arg.pid(1), Arg.uid(10_123), Arg.port(1), Arg.port(-3), Arg.errno(28), Arg.errno(77), Arg.errno(-1), Arg.status(-1),
            Arg.epochMs(1_764_316_800_000L), Arg.epochMs(3), Arg.dec(2.5, 2), Arg.dec(Double.NaN, 1), Arg.dec(1e9, 1),
            Arg.id(5), Arg.flag(false), Arg.recording("20261128_120000.000+0200_voip-DanaBank.ogg"), Arg.recording("Dr.Cohen"),
            Arg.host("192.168.1.5 Dana"), Arg.host("10.1.2.3"), Arg.ssid("Dana"), Arg.key("x"), Arg.pkg("com.bank.app"),
            Arg.mime("audio/x-dana"), Arg.lang("he"), Arg.svcState("running"), Arg.usbFunctions("mtp,adb"), Arg.uri("file:///x"), Arg.deviceModel(), Arg.appVersion(), Arg.romBuild(), Arg.romDisplay(), Arg.digest(ByteArray(32) { it.toByte() }),
            Arg.process("adbd", null), Arg.threadName(Thread("cv-x")), Arg.ourProcess("com.baba.callvault"), Arg.apkPath("/x"),
        )
        for (a in leaves) assertTrue("${a.kind}: '${a.render()}' is not in its grammar", ArgText.isValidOutput(a.kind, a.render()))
        assertFalse(ArgText.isValidOutput(ArgKind.COUNT, "501234567"))
        assertFalse(ArgText.isValidOutput(ArgKind.MIME, "audio/x-dana"))
        assertFalse(ArgText.isValidOutput(ArgKind.REC, "stamp=20261128120000000.ogg dir=voip-DanaBank"))
        assertFalse(ArgText.isValidOutput(ArgKind.HOST, "192.168.1.5"))
    }

    private fun installRealVocabulary() {
        val bytes = java.io.File(com.baba.callvault.guards.GuardKit.moduleDir, "src/main/assets/safelog_vocabulary.txt").readBytes()
        assertTrue(Vocabulary.install(Vocabulary.fromAsset(bytes)))
    }
}
