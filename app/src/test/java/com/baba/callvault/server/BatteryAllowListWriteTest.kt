/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.integrations.adb.RecorderWriteAnswer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #421: the recorder-side battery allow-list write (output strings measured on an Android 17 emulator). */
class BatteryAllowListWriteTest {

    private val pkg = "com.baba.callvault"

    @Test
    fun `added is ok`() {
        assertEquals("ok: Added: $pkg", BatteryAllowListWrite.run(pkg, { null }, { 0 to "Added: $it\n" }))
    }

    @Test
    fun `an unknown package is a failure even with exit 0`() {
        val a = BatteryAllowListWrite.run(pkg, { null }, { 0 to "Unknown package: $it\n" })
        assertTrue(a, a.startsWith("failed"))
    }

    @Test
    fun `a recording running refuses without running the command`() {
        var ran = false
        val a = BatteryAllowListWrite.run(pkg, { "a recording is running" }, { ran = true; 0 to "Added: $it" })
        assertEquals(RecorderWriteAnswer.REFUSED_CALL, RecorderWriteAnswer.parse(a))
        assertEquals(false, ran)
    }

    @Test
    fun `a command that did not run or threw is a failure`() {
        assertTrue(BatteryAllowListWrite.run(pkg, { null }, { null }).startsWith("failed"))
        assertTrue(BatteryAllowListWrite.run(pkg, { null }, { error("x") }).startsWith("failed"))
    }

    @Test
    fun `only a package name is ever passed to the shell`() {
        var ran = false
        for (bad in listOf("", "x; rm -rf /", "com.baba.callvault -", "a b", "../x")) {
            val a = BatteryAllowListWrite.run(bad, { null }, { ran = true; 0 to "Added:" })
            assertTrue(bad + " -> " + a, a.startsWith("refused"))
        }
        assertEquals(false, ran)
    }

    @Test
    fun `both recorder hosts answer through the shared implementation`() {
        val shared = RecorderServiceImpl::class.java.getMethod("allowBatteryUse")
        val shizuku = RecorderUserService::class.java.getMethod("allowBatteryUse")
        assertEquals(RecorderServiceImpl::class.java, shared.declaringClass)
        assertEquals(RecorderServiceImpl::class.java, shizuku.declaringClass)
    }

    @Test
    fun `the real implementation answers failed, not a crash, where the shell command cannot run`() {
        val a = RecorderServiceImpl("/nonexistent.apk").allowBatteryUse()
        assertTrue(a, a.startsWith("failed") || a.startsWith("refused"))
    }
}
