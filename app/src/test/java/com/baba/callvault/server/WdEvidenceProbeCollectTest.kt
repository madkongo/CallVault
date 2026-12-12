package com.baba.callvault.server

import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G04-A round 3 (BabApps #434): [WdEvidenceProbe.collect] end to end with a fake runner and a fake clock. A read that failed, timed out, exited non-zero or
 * was cut short is "na" (unknown), never "none"; the focus is read first; the whole call stays inside 3 s, graces included.
 */
class WdEvidenceProbeCollectTest {
    private sealed class Answer {
        class Text(val text: String, val exit: Int = 0) : Answer()
        class Hang(val partial: String) : Answer()
        class Boom(val e: Exception) : Answer()
    }

    private class Fake(val answer: (String) -> Answer) : WdEvidenceProbe.Runner {
        var nowNanos = 0L
        val calls = mutableListOf<Pair<String, Long>>()
        val commands = mutableListOf<List<String>>()
        override fun <T> run(command: Array<String>, capMs: Long, read: (InputStream) -> T): BoundedProcess.Outcome<T> {
            val name = command[0].substringAfterLast('/')
            calls += name to capMs
            commands += command.drop(1)
            return when (val a = answer(name)) {
                is Answer.Text -> { nowNanos += 5_000_000L; BoundedProcess.Outcome(read(ByteArrayInputStream(a.text.toByteArray())), false, a.exit, capMs) }
                // A killed process: the cap passes, then BoundedProcess's two graces (the worst case it can take).
                is Answer.Hang -> { nowNanos += (capMs + 1_000L) * 1_000_000L; BoundedProcess.Outcome(read(ByteArrayInputStream(a.partial.toByteArray())), true, null, capMs) }
                is Answer.Boom -> throw a.e
            }
        }
    }

    private val at = java.util.Calendar.getInstance().apply { set(2026, 10, 26, 16, 19, 55); set(java.util.Calendar.MILLISECOND, 0) }.timeInMillis
    private val focusText = "mCurrentFocus=Window{1 u0 com.android.settings/x}\nmAwake=true\nisKeyguardShowing=false\n"
    private val psText = "USER PID STIME ARGS\nshell 5 16:19:53 sleep 300\n"
    private val logText = "11-26 16:19:50.000  1  1 I adbd    : adb wifi stopped\n"

    private fun collect(f: Fake, sdk: Int = 34) = WdEvidenceProbe.collect(at, "com.baba.callvault", at, f, { f.nowNanos }, sdkInt = sdk)

    private fun field(wire: String, key: String) = wire.split(';').first { it.startsWith("$key=") }.removePrefix("$key=")

    private fun good(name: String): Answer = when (name) {
        "dumpsys" -> Answer.Text(focusText)
        "logcat" -> Answer.Text(logText)
        else -> Answer.Text(psText)
    }

    @Test
    fun `all reads answering gives every field, and the focus is read first`() {
        val f = Fake(::good)
        val w = collect(f)
        assertEquals("dumpsys", f.calls.first().first)
        assertEquals("pkg:com.android.settings", field(w, "focus"))
        assertEquals("none", field(w, "adbmgr")); assertEquals("foreign", field(w, "proc"))
    }

    @Test
    fun `a focus read that times out is na, not a no, and the others still answer`() {
        val f = Fake { if (it == "dumpsys") Answer.Hang("mCurrentFocus=Window{1 u0 com.android.settings/x}") else good(it) }
        val w = collect(f)
        assertEquals("na", field(w, "focus"))
        assertEquals("none", field(w, "adbmgr"))
    }

    @Test
    fun `logcat that exits non-zero (a rejected -T form) is na for every log field, never none`() {
        val w = collect(Fake { if (it == "logcat") Answer.Text("", exit = 1) else good(it) })
        assertEquals("na", field(w, "adbmgr")); assertEquals("na", field(w, "conn")); assertEquals("na", field(w, "cmd"))
        assertEquals("the ps fields are not affected", "foreign", field(w, "proc"))
    }

    @Test
    fun `ps that exits non-zero is na for both process fields`() {
        val w = collect(Fake { if (it == "ps") Answer.Text(psText, exit = 3) else good(it) })
        assertEquals("na", field(w, "proc")); assertEquals("na", field(w, "shizuku"))
    }

    @Test
    fun `partial output after a timeout is unknown, not nothing seen`() {
        val w = collect(Fake { if (it == "logcat") Answer.Hang(logText) else good(it) })
        assertEquals("na", field(w, "adbmgr"))
    }

    @Test
    fun `a log read that stops on its limit is partial, so unknown`() {
        val huge = (1..20_000).joinToString("\n") { "11-26 16:19:50.000  1  1 I adbd    : filler line number $it padding padding padding" }
        val w = collect(Fake { if (it == "logcat") Answer.Text(huge) else good(it) })
        assertEquals("na", field(w, "adbmgr")); assertEquals("na", field(w, "conn"))
    }

    @Test
    fun `a thrown error is na and an interrupt is restored, not swallowed`() {
        val w = collect(Fake { if (it == "logcat") Answer.Boom(IllegalStateException("x")) else good(it) })
        assertEquals("na", field(w, "adbmgr"))
        val w2 = collect(Fake { if (it == "ps") Answer.Boom(InterruptedException()) else good(it) })
        assertEquals("na", field(w2, "proc"))
        assertTrue("the interrupt flag is restored", Thread.interrupted())
    }

    @Test
    fun `even when every read hangs the whole call stays inside 3 s, graces included, and a read is skipped when it no longer fits`() {
        val f = Fake { Answer.Hang("") }
        val w = collect(f)
        assertTrue("took ${f.nowNanos / 1_000_000L} ms", f.nowNanos <= 3_000_000_000L)
        assertTrue("every cap was positive", f.calls.all { it.second in 1..1_500 })
        assertEquals("the focus is capped at 600 ms", 600L, f.calls.first().second)
        assertEquals("na", field(w, "focus")); assertEquals("na", field(w, "adbmgr")); assertEquals("na", field(w, "proc"))
        assertTrue("the last read did not fit and was never started", f.calls.size < 3)
    }

    // ---- #545 M5: `dumpsys window displays`, the full dump only when a field is missing ----

    private val displaysFixture: String by lazy {
        requireNotNull(javaClass.classLoader!!.getResourceAsStream("op9-dumpsys-window-displays.txt")) { "fixture missing" }
            .bufferedReader().readText()
    }

    @Test
    fun `the real OP9 displays dump answers the focus in one small read, and the full dump is never run`() {
        val f = Fake { if (it == "dumpsys") Answer.Text(displaysFixture) else good(it) }
        val w = collect(f)
        assertEquals("pkg:com.baba.callvault", field(w, "focus"))
        assertEquals(listOf(listOf("window", "displays")), f.commands.filter { it.firstOrNull() == "window" })
    }

    @Test
    fun `a displays dump without a needed field falls back to the full dump once and the same decision is made`() {
        var n = 0
        val f = Fake { if (it == "dumpsys") { n++; Answer.Text(if (n == 1) "mCurrentFocus=Window{1 u0 com.android.settings/x}\n" else focusText) } else good(it) }
        val w = collect(f)
        assertEquals("pkg:com.android.settings", field(w, "focus"))
        assertEquals(listOf(listOf("window", "displays"), listOf("window")), f.commands.filter { it.firstOrNull() == "window" })
    }

    @Test
    fun `when the full dump also lacks the fields the focus is na and no third read is made`() {
        val f = Fake { if (it == "dumpsys") Answer.Text("nothing useful\n") else good(it) }
        val w = collect(f)
        assertEquals("na", field(w, "focus"))
        assertEquals(2, f.commands.count { it.firstOrNull() == "window" })
    }

    @Test
    fun `a displays read that timed out is unknown and is not retried with the full dump`() {
        val f = Fake { if (it == "dumpsys") Answer.Hang("") else good(it) }
        collect(f)
        assertEquals(1, f.commands.count { it.firstOrNull() == "window" })
    }

    @Test
    fun `the parser finds all three fields in the real fixture`() {
        val lines = displaysFixture.lines().filter { "mCurrentFocus=" in it || "mAwake=" in it || "isKeyguardShowing=" in it }.joinToString("\n")
        assertTrue(WdEvidenceProbe.hasFocusFields(lines))
        assertEquals("pkg:com.baba.callvault", WdEvidenceProbe.focusOf(lines))
    }

    private val noKeyguardLine = "mCurrentFocus=Window{1 u0 com.android.settings/x}\nmAwake=true\n"

    @Test
    fun `on Android 11 a missing keyguard line is not asked for again with the full dump`() {
        val f = Fake { if (it == "dumpsys") Answer.Text(noKeyguardLine) else good(it) }
        val w = collect(f, sdk = 30)
        assertEquals("na", field(w, "focus"))
        assertEquals(1, f.commands.count { it.firstOrNull() == "window" })
    }

    @Test
    fun `from Android 12 a missing keyguard line does fall back to the full dump once`() {
        val f = Fake { if (it == "dumpsys") Answer.Text(noKeyguardLine) else good(it) }
        collect(f, sdk = 31)
        assertEquals(2, f.commands.count { it.firstOrNull() == "window" })
    }

    @Test
    fun `the default display decides, not a virtual display printed before it`() {
        val text = """
            WINDOW MANAGER DISPLAY CONTENTS (dumpsys window displays)
              Display: mDisplayId=7 (organized)
              mCurrentFocus=Window{9 u0 com.cast.app/x}
                mAwake=true
                isKeyguardShowing=false
              Display: mDisplayId=0 (organized)
              mCurrentFocus=Window{1 u0 com.android.settings/x}
                mAwake=false
                isKeyguardShowing=false
        """.trimIndent() + "\n"
        val w = collect(Fake { if (it == "dumpsys") Answer.Text(text) else good(it) })
        assertEquals("asleep", field(w, "focus"))
    }
}
