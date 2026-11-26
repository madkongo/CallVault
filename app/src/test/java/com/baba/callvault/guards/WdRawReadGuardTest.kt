package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G04-A (BabApps #434, N2-069): on Android 17 QPR3 the app's own read of `adb_wifi_enabled` can be redacted to 0 whatever the truth, so a
 * bare `Settings.Global.getInt(..., "adb_wifi_enabled")` that is taken as "off" is a wrong answer. The one raw read lives in
 * WirelessDebuggingReading (rawApp), which says so; every decision goes through its hide-aware reads. No baseline: it starts clean.
 */
class WdRawReadGuardTest {

    object Scanner {
        private val rawRead = Regex("""Settings\.Global\.get(?:Int|Long|Float|String)\s*\([^)]*(?:"adb_wifi_enabled"|AdbSettingsWriter\.WD\b|ADB_WIFI_ENABLED)""", RegexOption.DOT_MATCHES_ALL)

        fun scan(src: String): List<Hit> {
            val cl = GuardKit.clean(src)
            return rawRead.findAll(cl.code).map { cl.hit(it.range.first) }.toList()
        }
    }

    @Test
    fun noRawReadOfTheSwitchOutsideTheReadingObject() {
        val found = GuardKit.mainSources()
            .filter { (path, _) -> !path.endsWith("WirelessDebuggingReading.kt") }
            .mapNotNull { (p, s) -> Scanner.scan(s).takeIf { it.isNotEmpty() }?.let { p to it } }
        val message = found.joinToString("\n") { (p, h) -> "$p\n" + h.joinToString("\n") { "  line ${it.line}: ${it.text}" } }
        assertTrue("A raw read of adb_wifi_enabled may be redacted; use WirelessDebuggingReading (state / stateWithoutBlocking / rawApp):\n$message", found.isEmpty())
    }

    @Test
    fun theScannerSeesTheShapesItMustCatch() {
        val oneLine = "val x = Settings.Global.getInt(context.contentResolver, \"adb_wifi_enabled\", 0)"
        val wrapped = "val y = runCatching { android.provider.Settings.Global.getInt(\n    resolver,\n    \"adb_wifi_enabled\",\n) }"
        val other = "val z = Settings.Global.getInt(cr, \"adb_enabled\", 0)"
        val uri = "Settings.Global.getUriFor(\"adb_wifi_enabled\")"
        assertEquals(1, Scanner.scan(oneLine).size)
        assertEquals(1, Scanner.scan(wrapped).size)
        assertEquals(0, Scanner.scan(other).size)
        assertEquals("an observer registration is not a read", 0, Scanner.scan(uri).size)
        assertEquals(1, Scanner.scan("val a = Settings.Global.getInt(cr, AdbSettingsWriter.WD, 0)").size)
        assertEquals(1, Scanner.scan("val a = android.provider.Settings.Global.getInt(cr, Settings.Global.ADB_WIFI_ENABLED)").size)
    }
}
