package com.baba.callvault.utils.safelog

import com.baba.callvault.utils.safelog.templates.RecorderLines
import com.baba.callvault.utils.safelog.templates.WriterLines
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B2 F0a (BabApps #484, design W3-G12B2 §5.3, §10 "a SafeWire round trip of every kind; decode refusals"): a field
 * goes out and comes back the same; anything that is not exactly a field, or whose template, enum, constant, class or
 * method does not resolve, is refused (`<bad:KIND>` or a skeleton) and never throws. Leak samples: Dana, Cohen, 192.168.
 */
class SafeWireTest {

    @After
    fun tearDown() {
        LogSalt.resetForTest()
        Vocabulary.resetForTest()
    }

    private enum class Mode { DIRECT, HANDOFF }

    private enum class Keyed(override val logKey: String) : LogKeyed { APP_START("app-start") }

    private val T = RecorderLines.UNTRUSTED_TEXT
    private val SOH = '\u0001'
    private val STX = '\u0002'
    private val US = '\u001F'
    private val RS = '\u001E'
    private val head = "${SOH}SL2$US"

    private fun roundTrip(line: SafeLine): SafeLine = SafeWire.decode(SafeWire.encode(line), trusted = true)

    @Test
    fun everyKindComesBackTheSame() {
        LogSalt.install("0123456789abcdef0123")
        val args = listOf(
            Arg.count(5), Arg.seq(2), Arg.ms(-3), Arg.ms(Long.MAX_VALUE), Arg.bytes(7), Arg.seconds(9), Arg.pid(1), Arg.uid(10_123),
            Arg.port(5555), Arg.port(-1), Arg.errno(28), Arg.errno(77), Arg.status(-1), Arg.epochMs(1_764_316_800_000L), Arg.epochMs(1),
            Arg.dec(2.5, 2), Arg.id(5), Arg.flag(true), Arg.code(Mode.HANDOFF), Arg.code(java.util.concurrent.TimeUnit.SECONDS),
            Arg.cls(IllegalStateException()), Arg.cls(String::class), Arg.failure(IllegalStateException("Dana")),
            Arg.failure(java.io.IOException("x ENOSPC /Dana")), Arg.recording("20261128_120000.000+0200_in_Dana Cohen.ogg"),
            Arg.host("192.168.1.5"), Arg.ssid("Dana"), Arg.key("x"), Arg.pkg("com.bank.app"), Arg.pkg("com.whatsapp"), Arg.knownAppOrKey("com.jemcik.jemrec"), Arg.knownAppOrKey("com.bank.app"), Arg.mime("audio/ogg"),
            Arg.lang("he"), Arg.svcState("running"), Arg.usbFunctions("mtp,adb"), Arg.uri("content://media/external/audio/1"), Arg.deviceModel(), Arg.appVersion(), Arg.romBuild(), Arg.romDisplay(), Arg.digest(ByteArray(32) { it.toByte() }),
            Arg.process("adbd", null), Arg.threadName(Thread("cv-keepalive-io")), Arg.region("IL(sim)"), Arg.ourProcess("com.baba.callvault:recorder"),
            Arg.apkPath("/data/app/~~a1/com.baba.callvault-b2/base.apk"), Arg.skeleton("connected Dana {} 501234567"),
            Arg.systemLine("11-28 12:00:00.000  1234  1235 I ActivityManager: Start proc 1234:com.bank.app/u0a1 for Dana", 10_000, emptySet()),
            Arg.line(SafeLine.of(T, Arg.count(1), Arg.line(SafeLine.of(T, Arg.flag(false))))),
            Arg.list(listOf(Arg.count(1), Arg.host("10.0.0.1"), Arg.line(SafeLine.of(T, Arg.count(2)))), ListSep.BAR),
        )
        for (a in args) {
            val line = SafeLine.of(T, a)
            val back = roundTrip(line)
            // A system line is shaped again on decode (design §5.3): the same head, a skeleton of the message.
            val want = if (a.kind == ArgKind.SYSLINE) SafeSkeleton.reshapeSystemLine(line.render(), Vocabulary.installed()) else line.render()
            assertEquals("${a.kind}", want, back.render())
            assertSame(T, back.template)
        }
        val sys = roundTrip(SafeLine.of(T, args.first { it.kind == ArgKind.SYSLINE })).render()
        assertTrue(sys, sys.startsWith("11-28 12:00:00.000  1234  1235 I ActivityManager: "))
        listOf("Dana", "bank").forEach { assertFalse("$it in $sys", sys.contains(it)) }
        val all = SafeLine.of(WriterLines.VOCABULARY_HASH_MISMATCH, *args.filter { it.kind != ArgKind.SYSLINE }.toTypedArray())
        assertEquals(all.render(), roundTrip(all).render())
        ArgKind.entries.forEach { k -> assertTrue("kind $k has no round-trip sample", args.any { it.kind == k }) }
    }

    @Test
    fun theWireNeverCarriesAMessageOrAName() {
        val wire = SafeWire.encode(SafeLine.of(T, Arg.failure(IllegalStateException("Dana Cohen")), Arg.recording("20261128_120000.000+0200_in_Dana Cohen.ogg"), Arg.host("192.168.1.5")))
        listOf("Dana", "Cohen", "192.168").forEach { assertFalse(it, wire.contains(it)) }
    }

    @Test
    fun anUntrustedOrPlainFieldIsASkeleton() {
        val wire = SafeWire.encode(SafeLine.of(T, Arg.count(5)))
        val untrusted = SafeWire.decode(wire, trusted = false)
        assertSame(T, untrusted.template)
        assertFalse(untrusted.render().contains('\u0001'))
        assertFalse("an untrusted field must never be decoded", untrusted.render() == "5")
        val plain = SafeWire.decode("open failed for Dana Cohen 0501234567", trusted = true).render()
        listOf("Dana", "Cohen", "0501234567").forEach { assertFalse("$it in $plain", plain.contains(it)) }
    }

    /** Security M2: the marker in the MIDDLE of plain text (a crafted file name) is never decoded, and its control bytes go. */
    @Test
    fun aMarkerInsideTextIsNotDecoded() {
        val inner = SafeWire.encode(SafeLine.of(T, Arg.count(5)))
        for (text in listOf("name Dana\n$inner", "$inner tail", "x$inner")) {
            val out = SafeWire.decode(text, trusted = true).render()
            assertFalse(out, out.contains("Dana"))
            assertTrue(out, out.none { it < ' ' })
            assertFalse(out, out == "5")
        }
    }

    @Test
    fun decodeRefusals() {
        fun field(id: String, vararg args: String) = head + id + args.joinToString("") { "$US$it" } + STX
        fun one(kind: String, payload: String) = SafeWire.decode(field(T.wireId, "$kind$RS$payload"), true).render()
        // an unknown template: the field is kept as a skeleton, never as text
        val unknown = SafeWire.decode(field("ADB.NOT_A_TEMPLATE", "COUNT${RS}5"), true)
        assertSame(T, unknown.template)
        // an unknown enum class, a class outside com.baba.callvault, a missing constant
        assertEquals("<bad:CODE>", one("CODE", "com.baba.callvault.NoSuchEnum.X"))
        assertEquals("<bad:CODE>", one("CODE", "java.util.concurrent.TimeUnit.SECONDS"))
        assertEquals("<bad:CODE>", one("CODE", "${Mode::class.java.name}.Dana"))
        assertEquals("HANDOFF", one("CODE", "${Mode::class.java.name}.HANDOFF"))
        assertEquals("app-start", one("CODE", "${Keyed::class.java.name}.APP_START"))
        assertEquals("<bad:REGION>", one("REGION", "Dana"))
        assertEquals("<bad:THREAD>", one("THREAD", "cv-dana-cohen"))
        // an unresolvable class, a name too long, a name that is not a class name
        assertEquals("<bad:CLASS>", one("CLASS", "com.baba.Dana"))
        assertEquals("<bad:CLASS>", one("CLASS", "java." + "a".repeat(300)))
        assertEquals("<bad:CLASS>", one("CLASS", "Dana Cohen"))
        // a failure whose frame names a method the class does not declare, or a class outside com.baba., or an unknown errno
        val ok = FailureText.wire(FailureText.facts(IllegalStateException("x")))
        assertTrue(one("FAIL", ok).startsWith("IllegalStateException (at SafeWireTest"))
        assertEquals("<bad:FAIL>", one("FAIL", ok.split('|').toMutableList().also { it[5] = "danaCohen" }.joinToString("|")))
        assertEquals("<bad:FAIL>", one("FAIL", ok.split('|').toMutableList().also { it[4] = "java.lang.String" }.joinToString("|")))
        assertEquals("<bad:FAIL>", one("FAIL", "java.io.IOException|1|EDANA|-|-|-|-"))
        assertEquals("<bad:FAIL>", one("FAIL", "com.bank.DanaException|0|-|-|-|-|-"))
        assertEquals("<bad:FAIL>", one("FAIL", "java.lang.String|0|-|-|-|-|-"))
        // closed grammars: a name in any leaf is refused
        assertEquals("<bad:COUNT>", one("COUNT", "501234567"))
        assertEquals("<bad:REC>", one("REC", "stamp=20261128120000000.ogg dir=voip-DanaBank"))
        assertEquals("<bad:HOST>", one("HOST", "192.168.1.5"))
        assertEquals("<bad:PKG>", one("PKG", "com.bank.app"))
        assertEquals("<bad:MIME>", one("MIME", "audio/x-dana"))
        assertEquals("<bad:FLAG>", one("FLAG", "Dana"))
        assertEquals("<bad:KIND>", one("DANA", "Cohen"))
        assertEquals("<bad:LINE>", one("LINE", "Dana"))
        assertEquals("<bad:LIST>", one("LIST", "Dana"))
        // control characters and a broken frame
        val broken = SafeWire.decode(head + T.wireId + "${US}COUNT${RS}5", true).render()
        assertTrue(broken, broken.none { it < ' ' })
        assertFalse(SafeWire.decode(field(T.wireId, "COUNT${RS}5\u0003Dana"), true).render().contains("Dana"))
    }

    @Test
    fun aSkeletonOnTheWireIsShapedAgain() {
        val out = SafeWire.decode(head + T.wireId + "${US}SKEL${RS}Dana Cohen 0501234567$STX", true).render()
        listOf("Dana", "Cohen", "0501234567").forEach { assertFalse("$it in $out", out.contains(it)) }
    }

    @Test
    fun nestingStopsAtTheDepthLimit() {
        var line = SafeLine.of(T, Arg.count(1))
        repeat(6) { line = SafeLine.of(T, Arg.line(line)) }
        val back = roundTrip(line).render()
        assertTrue(back, back.contains("<bad:LINE>"))
        var deep = "${head}${T.wireId}${US}COUNT${RS}1$STX"
        repeat(6) { deep = "${head}${T.wireId}${US}LINE$RS$deep$STX" }
        assertSame(T, SafeWire.decode(deep, true).template)
    }

    @Test
    fun classLookupsAreBudgeted() {
        val b = WireBudget()
        val f = b.forField()
        repeat(WireBudget.PER_FIELD) { assertTrue(f.take()) }
        assertFalse(f.take())
        val read = WireBudget()
        repeat(WireBudget.PER_READ) { read.forField().take() }
        assertFalse(read.forField().take())
    }

    @Test
    fun rewriteReplacesEachFieldByItsRenderAndLeavesOtherTextAlone() {
        val a = SafeWire.encode(SafeLine.of(T, Arg.count(1)))
        val b = SafeWire.encode(SafeLine.of(T, Arg.flag(true)))
        assertFalse(SafeWire.hasField("finish: id=1 state=FINALISED"))
        assertTrue(SafeWire.hasField("x $a"))
        val machine = "finish: id=1\nlevels ch=2"
        assertSame(machine, SafeWire.rewrite(machine, trusted = true).plain)
        val r = SafeWire.rewrite("p $a;\n$b q", trusted = true)
        assertEquals("p 1;\ntrue q", r.plain)
        assertEquals(listOf("1", "true"), r.lines.map { it.render() })
    }
}
