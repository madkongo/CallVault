/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Lows row 32: the publisher asks about the same kept file every pass; the answer is remembered while the file is unchanged. */
class PlayableCacheTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private var probes = 0

    @Before
    fun setUp() = PlayableFile.clearCacheForTest()

    @After
    fun tearDown() {
        PlayableFile.probeForTest = null
        PlayableFile.clearCacheForTest()
    }

    private fun file(text: String, modified: Long): File = tmp.newFile().also { it.writeText(text); it.setLastModified(modified) }

    @Test
    fun `an unchanged file is probed once`() {
        val f = file("abc", 1_000_000L)
        PlayableFile.probeForTest = { probes++; false }

        repeat(5) { assertFalse(PlayableFile.check(f)) }

        assertEquals(1, probes)
    }

    @Test
    fun `a changed size or last-modified is probed again`() {
        val f = file("abc", 1_000_000L)
        PlayableFile.probeForTest = { probes++; probes >= 3 }

        assertFalse(PlayableFile.check(f))
        f.writeText("abcdef"); f.setLastModified(1_000_000L)
        assertFalse("size changed", PlayableFile.check(f))
        f.setLastModified(2_000_000L)
        assertTrue("mtime changed", PlayableFile.check(f))
        assertEquals(3, probes)
    }

    @Test
    fun `a probe that failed to run is not remembered`() {
        val f = file("abc", 1_000_000L)
        PlayableFile.probeForTest = { probes++; if (probes == 1) null else true }

        assertFalse(PlayableFile.check(f))
        assertTrue(PlayableFile.check(f))
        assertEquals(2, probes)
    }
}
