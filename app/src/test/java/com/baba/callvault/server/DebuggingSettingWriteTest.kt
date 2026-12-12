/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #407: the recorder writes an allow-listed `adb_*` setting as the shell. */
class DebuggingSettingWriteTest {

    private val written = mutableListOf<Pair<String, String>>()
    private val put: (String, String) -> Pair<Int, String>? = { k, v -> written += k to v; 0 to "" }

    @Test
    fun `the four debugging keys are allowed with their values`() {
        assertNull(DebuggingSettingWrite.refusal("adb_wifi_enabled", "1"))
        assertNull(DebuggingSettingWrite.refusal("adb_wifi_enabled", "0"))
        assertNull(DebuggingSettingWrite.refusal("adb_enabled", "1"))
        assertNull(DebuggingSettingWrite.refusal("allow_charging_adb", "1"))
        assertNull(DebuggingSettingWrite.refusal("adb_allowed_connection_time", "0"))
        assertNull(DebuggingSettingWrite.refusal("adb_allowed_connection_time", "604800000"))
    }

    @Test
    fun `any other key is refused, whatever the value`() {
        listOf("development_settings_enabled", "install_non_market_apps", "ADB_ENABLED", "adb_enabled ", "adb_enabled; reboot", "", null)
            .forEach { key ->
                val why = DebuggingSettingWrite.refusal(key, "1")
                assertTrue("$key must be refused", why != null && why.startsWith("refused"))
            }
    }

    @Test
    fun `a switch takes only 0 or 1, and the time limit only digits`() {
        listOf("2", "-1", "true", "", " 1", "1 ", "1;id", null).forEach { value ->
            assertTrue("adb_wifi_enabled=$value", DebuggingSettingWrite.refusal("adb_wifi_enabled", value)!!.startsWith("refused"))
        }
        listOf("-1", "1e9", "12 3", "", "1234567890123", null).forEach { value ->
            assertTrue("time=$value", DebuggingSettingWrite.refusal("adb_allowed_connection_time", value)!!.startsWith("refused"))
        }
    }

    @Test
    fun `a good write runs the command once and answers ok`() {
        val answer = DebuggingSettingWrite.run("adb_wifi_enabled", "1", busyReason = { null }, put = put)
        assertEquals("ok", answer)
        assertEquals(listOf("adb_wifi_enabled" to "1"), written)
    }

    @Test
    fun `nothing is written while a recording is running`() {
        val answer = DebuggingSettingWrite.run("adb_wifi_enabled", "0", busyReason = { "a recording is running" }, put = put)
        assertEquals("refused: call in progress (a recording is running)", answer)
        assertTrue(written.isEmpty())
    }

    @Test
    fun `a refused key never reaches the shell`() {
        val answer = DebuggingSettingWrite.run("install_non_market_apps", "1", busyReason = { null }, put = put)
        assertTrue(answer.startsWith("refused"))
        assertTrue(written.isEmpty())
    }

    @Test
    fun `a command that fails, prints something or never runs is a failure with its reason`() {
        assertEquals("failed: exit 1: boom", DebuggingSettingWrite.run("adb_enabled", "1", { null }, { _, _ -> 1 to "boom\n" }))
        assertTrue(DebuggingSettingWrite.run("adb_enabled", "1", { null }, { _, _ -> 0 to "Exception occurred" }).startsWith("failed"))
        assertTrue(DebuggingSettingWrite.run("adb_enabled", "1", { null }, { _, _ -> null }).startsWith("failed"))
        assertTrue(DebuggingSettingWrite.run("adb_enabled", "1", { null }, { _, _ -> error("x") }).startsWith("failed"))
    }

    @Test
    fun `both recorder hosts answer the call through the shared implementation`() {
        // RecorderServiceImpl is the one class behind the standalone daemon and the Shizuku user service; neither may override it.
        val shared = RecorderServiceImpl::class.java.getMethod("setDebuggingSetting", String::class.java, String::class.java)
        val shizuku = RecorderUserService::class.java.getMethod("setDebuggingSetting", String::class.java, String::class.java)
        assertEquals(RecorderServiceImpl::class.java, shared.declaringClass)
        assertEquals(RecorderServiceImpl::class.java, shizuku.declaringClass)
    }

    @Test
    fun `the real recorder implementation refuses a key off the list without touching the shell`() {
        val answer = RecorderServiceImpl("/nonexistent.apk").setDebuggingSetting("install_non_market_apps", "1")
        assertTrue(answer, answer.startsWith("refused"))
    }

    // BabApps #411: no rewrite of the value a switch already holds.

    @Test
    fun `a switch that already holds the value is not written and the answer says so`() {
        val answer = DebuggingSettingWrite.run("adb_enabled", "1", busyReason = { null }, put = put, current = { "1\n" })
        assertTrue(answer, answer.startsWith("already"))
        assertTrue(written.isEmpty())
    }

    @Test
    fun `a different, unset or unreadable current value writes as asked`() {
        for (now in listOf("0", "null", "", null)) {
            written.clear()
            assertEquals("ok", DebuggingSettingWrite.run("adb_wifi_enabled", "1", busyReason = { null }, put = put, current = { now }))
            assertEquals(listOf("adb_wifi_enabled" to "1"), written)
        }
        written.clear()
        assertEquals("ok", DebuggingSettingWrite.run("adb_wifi_enabled", "1", busyReason = { null }, put = put, current = { throw IllegalStateException("x") }))
    }

    @Test
    fun `a call still wins over the already answer`() {
        val answer = DebuggingSettingWrite.run("adb_enabled", "1", busyReason = { "call" }, put = put, current = { "1" })
        assertTrue(answer, answer.startsWith(DebuggingSettingWrite.REFUSED_CALL_PREFIX))
    }
}
