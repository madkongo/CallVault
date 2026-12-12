/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.SafeLine
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G07-E (#368): the recorder answers the two USB / Wireless debugging reads in process, bounded, with a capped spawn fallback and one text shape. */
class RecorderSettingReadTest {

    private val lines = mutableListOf<SafeLine>()
    private var spawns = 0
    private var now = 1_000L

    private fun reader(
        perDay: Int = 2,
        spawnText: String? = "1\n",
        inProcess: (String) -> Result<String?>?,
    ) = RecorderSettingRead(
        inProcess = inProcess,
        spawn = { spawns++; spawnText },
        allowance = SpawnAllowance(perDay),
        nowMs = { now },
        log = { lines += it },
    )

    @Test
    fun `an in-process value answers with no spawn and no line`() {
        val r = reader { Result.success("0") }
        assertEquals("0", r.answer("setting_adb_enabled"))
        assertEquals(0, spawns)
        assertTrue(lines.isEmpty())
    }

    @Test
    fun `the in-process and the spawned answers have the same text`() {
        val inProcess = reader { Result.success("1") }.answer("setting_adb_wifi_enabled")
        val spawned = reader { null }.answer("setting_adb_wifi_enabled")
        assertEquals("1", inProcess)
        assertEquals(inProcess, spawned)
    }

    @Test
    fun `an unset setting reads null as the settings command prints it, without a spawn`() {
        val r = reader { Result.success(null) }
        assertEquals("null", r.answer("setting_adb_enabled"))
        assertEquals(0, spawns)
    }

    @Test
    fun `only the two named reads are answered here`() {
        val r = reader { Result.success("1") }
        assertNull(r.answer("setting_dev_options"))
        assertNull(r.answer(""))
    }

    @Test
    fun `a throw falls back to one spawn and says which class, once`() {
        val r = reader { Result.failure(IllegalStateException("no provider")) }
        assertEquals("1", r.answer("setting_adb_enabled"))
        assertEquals("1", r.answer("setting_adb_enabled"))
        assertEquals(2, spawns)
        assertEquals(1, lines.size)
        assertTrue(lines.single().render(), lines.single().render().contains("IllegalStateException"))
        assertTrue(lines.single().render(), !lines.single().render().contains("no provider"))
    }

    @Test
    fun `a timeout falls back to a spawn and says so once`() {
        val r = reader(perDay = 5) { null }
        r.answer("setting_adb_enabled"); r.answer("setting_adb_enabled"); r.answer("setting_adb_enabled")
        assertEquals(3, spawns)
        assertEquals(1, lines.size)
    }

    @Test
    fun `past the spawn allowance the read answers null and nothing more is spawned`() {
        val r = reader(perDay = 2) { null }
        assertEquals("1", r.answer("setting_adb_enabled"))
        assertEquals("1", r.answer("setting_adb_enabled"))
        assertNull(r.answer("setting_adb_enabled"))
        assertEquals(2, spawns)
    }

    @Test
    fun `the allowance comes back the next day`() {
        val r = reader(perDay = 1) { null }
        assertEquals("1", r.answer("setting_adb_enabled"))
        assertNull(r.answer("setting_adb_enabled"))
        now += 24 * 60 * 60 * 1000L
        assertEquals("1", r.answer("setting_adb_enabled"))
    }

    @Test
    fun `a failed spawn is no reading`() {
        val r = reader(spawnText = null) { null }
        assertNull(r.answer("setting_adb_enabled"))
    }

    @Test
    fun `a hung in-process read returns no reading within the cap and the spawn answers`() {
        val release = CountDownLatch(1)
        val bounded = BoundedReader(50, "cv-test-setting-read")
        val r = reader { key -> bounded.read { release.await(5, TimeUnit.SECONDS); Result.success(key) } }
        try {
            assertEquals("1", r.answer("setting_adb_enabled"))
            assertEquals(1, spawns)
        } finally { release.countDown() }
    }
}
