/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** BabApps #701 point 4: a recorder that dies AFTER its start leaves one record of its own, beside the start-up ring, and the previous handler still runs. */
class RecorderCrashLogTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private var before: Thread.UncaughtExceptionHandler? = null
    private val chained = ArrayList<Throwable>()

    @Before
    fun setUp() {
        RecorderStartupLog.forgetForTest()
        before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, t -> chained += t }
    }

    @After
    fun tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(before)
        RecorderStartupLog.forgetForTest()
    }

    private fun die(t: Throwable) = Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), t)

    @Test
    fun `a crash after the start is written once to its own file, leaves the start-up ring alone and still reaches the previous handler`() {
        val ring = File(tmp.root, "ring"); val crash = File(tmp.root, "crash")
        RecorderStartupLog.install(2000, 77, ring, crash)
        RecorderStartupLog.markStarted()
        val first = IllegalStateException("the call with Dana Cohen")
        die(first)
        val written = RecorderCrashLog.dump(crash)
        die(RuntimeException("a second thread falls over"))

        assertFalse("the start-up ring is not touched", ring.exists())
        assertEquals("one record per process", written, RecorderCrashLog.dump(crash))
        assertEquals("the previous handler ran each time", 2, chained.size)
        assertTrue(chained.first() === first)
        val record = RecorderCrashLog.parse(written)!!
        assertEquals(77, record.pid)
        assertEquals("the file it belongs to", 2000, record.uid)
        assertTrue("$record", record.epochMs > 0)
        assertFalse("never the message", written.contains("Dana"))
    }

    @Test
    fun `a file that cannot be written never throws and the previous handler still runs`() {
        RecorderStartupLog.install(2000, 77, File(tmp.root, "ring"), tmp.newFolder("a-folder-in-its-place"))
        RecorderStartupLog.markStarted()
        die(IllegalStateException("x"))
        assertEquals(1, chained.size)
    }

    @Test
    fun `an empty, cut or foreign text is no record`() {
        for (text in listOf("", "v1;1;b;0;2", "v2;1;b;0;2;x", "v1;x;b;0;2;x", "v1;1;b;0;2;no typed field")) assertNull(text, RecorderCrashLog.parse(text))
        assertEquals("", RecorderCrashLog.dump(File(tmp.root, "missing")))
    }
}
