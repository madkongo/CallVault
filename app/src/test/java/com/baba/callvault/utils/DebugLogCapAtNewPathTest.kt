/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16 §5.2 (r3, L4): the debug log no longer gives way when the phone is full, so its existing size cap must hold at the new path.
 * The cap is AppLogger's own (MAX_LOG_LINES, LINES_TO_KEEP), applied by the trim AppLogger's writer calls.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DebugLogCapAtNewPathTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @After
    fun clean() {
        DebugLogFile.location(context).delete()
    }

    @Test
    fun `a log at the cap is trimmed to the kept lines at the noBackupFilesDir path`() {
        val log = DebugLogFile.location(context)
        assertTrue(log.canonicalPath.startsWith(context.noBackupFilesDir.canonicalPath))
        log.parentFile?.mkdirs()
        log.bufferedWriter().use { w -> repeat(AppLogger.MAX_LOG_LINES) { w.write("line $it\n") } }

        val left = DebugLogFile.trim(log, AppLogger.LINES_TO_KEEP)

        assertEquals(AppLogger.LINES_TO_KEEP, left)
        val lines = log.readLines()
        assertEquals(AppLogger.LINES_TO_KEEP, lines.size)
        assertEquals("the newest lines are kept", "line ${AppLogger.MAX_LOG_LINES - 1}", lines.last())
        assertTrue("the cap is below what it trims from", AppLogger.LINES_TO_KEEP < AppLogger.MAX_LOG_LINES)
    }

    @Test
    fun `the writer rotates the file it opened, at the cap`() {
        val init = com.baba.callvault.system.storage.G16dSource.body("utils/AppLogger.kt", "fun init(")
        val rotate = init.substring(init.indexOf("if (lineCount >= MAX_LOG_LINES)"))
        assertTrue(init, rotate.contains("DebugLogFile.trim(file, LINES_TO_KEEP)"))
    }
}
