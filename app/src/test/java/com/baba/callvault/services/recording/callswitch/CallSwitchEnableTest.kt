/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The #393 enable gate: ON by default for release and debug (owner decision 2026-12-04), turned off only by -PwifiCallSwitch=false. */
class CallSwitchEnableTest {

    @Test fun `the gate follows the build flag and nothing else`() {
        assertTrue(CallSwitchEnable.isOn(true)); assertFalse(CallSwitchEnable.isOn(false))
    }

    private fun gradle(): String = listOf(File("build.gradle.kts"), File("app/build.gradle.kts")).first { it.exists() }.readText()

    /** The text of the named build type's block, by brace matching (never a fixed window). */
    private fun block(src: String, name: String): String {
        val start = Regex("""\n\s{8}$name\s*\{""").find(src, src.indexOf("buildTypes {"))!!.range.last
        var depth = 1; var i = start + 1
        while (depth > 0) { when (src[i]) { '{' -> depth++; '}' -> depth-- }; i++ }
        return src.substring(start, i)
    }

    @Test fun `a release build is on unless -PwifiCallSwitch=false is passed`() {
        val release = block(gradle(), "release")
        assertTrue(release.contains("""buildConfigField("boolean", "WIFI_CALL_SWITCH", (project.findProperty("wifiCallSwitch") != "false").toString())"""))
        assertFalse(release.contains("""(project.findProperty("wifiCallSwitch") == "true")"""))
    }

    @Test fun `a debug build is on unless -PwifiCallSwitch=false is passed`() {
        val debug = block(gradle(), "debug")
        assertTrue(debug.contains("""buildConfigField("boolean", "WIFI_CALL_SWITCH", (project.findProperty("wifiCallSwitch") != "false").toString())"""))
        assertFalse(debug.contains("""(project.findProperty("wifiCallSwitch") == "true")"""))
    }

    @Test fun `a test override wins over the build and is cleared by null`() {
        CallSwitchEnable.overrideForTest(true); assertTrue(CallSwitchEnable.isOn())
        CallSwitchEnable.overrideForTest(false); assertFalse(CallSwitchEnable.isOn())
        CallSwitchEnable.overrideForTest(null)
    }

    @Test fun `there is exactly one place that reads the build flag`() {
        val root = File("src/main/java").let { if (it.exists()) it else File("app/src/main/java") }
        val readers = root.walkTopDown().filter { it.extension == "kt" && it.readText().contains("BuildConfig.WIFI_CALL_SWITCH") }.map { it.name }.toList()
        assertEquals(listOf("CallSwitchEnable.kt"), readers)
    }

    @Test fun `the test override does nothing in a build that is not a debug build`() {
        val root = File("src/main/java").let { if (it.exists()) it else File("app/src/main/java") }
        val src = File(root, "com/baba/callvault/services/recording/callswitch/CallSwitchEnable.kt").readText()
        assertTrue(src.contains("if (BuildConfig.DEBUG) testOverride = on"))
    }
}
