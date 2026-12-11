/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections

/**
 * G12-A1, review M2 (design §2.1, §9): `cv-state` is separate from the line queue and never drops. 600 line posts fill the line
 * queue past its bound; the one history write posted after them still lands, and before any queued line.
 */
class StateQueueNeverDropsTest {

    private val order: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Before
    fun setUp() = AlwaysOnWriter.resetForTest()

    @After
    fun tearDown() = AlwaysOnWriter.resetForTest()

    @Test
    fun `600 line posts plus one history write - the write lands, first`() {
        AlwaysOnWriter.holdForTest = true
        val sink = AlwaysOnWriter.Sink { _, line -> order += line }
        repeat(600) { AlwaysOnWriter.post(it.toLong(), sink, marker(it)) }
        AlwaysOnWriter.postState { order += "history write" }
        assertTrue(AlwaysOnWriter.flush())
        assertEquals(1, order.count { it == "history write" })
        assertEquals("served before the queued lines", "history write", order.first())
    }

    @Test
    fun `a state write that throws does not stop the next one`() {
        AlwaysOnWriter.holdForTest = true
        AlwaysOnWriter.postState { throw IllegalStateException("prefs") }
        AlwaysOnWriter.postState { order += "second" }
        AlwaysOnWriter.flush()
        assertEquals(listOf("second"), order.toList())
    }
}
