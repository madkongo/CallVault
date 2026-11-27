package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G06-A (BabApps #436, CH08 / M6): the heavy ADB lock is a [com.baba.callvault.integrations.adb.HeavyAdbLock]. Kotlin
 * compiles `synchronized(x)` on ANY object, so a site left behind (or rebased in) that writes `synchronized(...heavyAdbLock)`
 * would lock the wrapper's own monitor and exclude nothing against the ReentrantLock inside. The old name
 * `heavyOperationLock` is gone, so a stale site fails to compile; this guard catches the new name. No baseline: it starts clean.
 */
class HeavyLockMonitorGuardTest {

    object Scanner {
        private val monitorOnHeavyLock = Regex("""\bsynchronized\s*\(\s*[\w.]*\b(?:heavyAdbLock|heavyOperationLock)\b""")

        fun scan(src: String): List<Hit> {
            val cl = GuardKit.clean(src)
            return monitorOnHeavyLock.findAll(cl.code).map { cl.hit(it.range.first) }.toList()
        }
    }

    @Test
    fun noMonitorIsTakenOnTheHeavyAdbLock() {
        val found = GuardKit.mainSources()
            .mapNotNull { (p, s) -> Scanner.scan(s).takeIf { it.isNotEmpty() }?.let { p to it } }
        val message = found.joinToString("\n") { (p, h) -> "$p\n" + h.joinToString("\n") { "  line ${it.line}: ${it.text}" } }
        assertTrue(
            "synchronized(...) on the heavy ADB lock excludes nothing: use heavyAdbLock.withLockWaiting / withLockBlocking:\n$message",
            found.isEmpty(),
        )
    }

    @Test
    fun theScannerSeesTheShapesItMustCatch() {
        assertEquals(1, Scanner.scan("val x = synchronized(AdbShell.heavyAdbLock) { 1 }").size)
        assertEquals(1, Scanner.scan("fun a() = synchronized(heavyAdbLock) {\n}").size)
        assertEquals(1, Scanner.scan("synchronized ( com.baba.callvault.integrations.adb.AdbShell.heavyOperationLock ) { }").size)
        assertEquals(0, Scanner.scan("AdbShell.heavyAdbLock.withLockBlocking(\"x\") { }").size)
        assertEquals(0, Scanner.scan("synchronized(connectLock) { }").size)
        assertEquals("a comment is not a site", 0, Scanner.scan("// synchronized(AdbShell.heavyAdbLock) was the old shape").size)
    }
}
