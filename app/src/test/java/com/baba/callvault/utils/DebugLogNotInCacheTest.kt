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
import com.baba.callvault.system.storage.DriveCopyProtocol
import com.baba.callvault.system.storage.G16dSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G16 §5.2 / §7 (M7): the call-start `allocateBytes` may clear every app's cache, CallVault's included. The debug log (needed exactly
 * in a storage-full report) and the copier's list file (one the copier may be writing) are therefore NOT under `cacheDir`, and the
 * log an earlier version kept there is moved across once. Through the functions AppLogger and DriveCopyHandler really call.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DebugLogNotInCacheTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val oldLog get() = File(context.cacheDir, DebugLogFile.NAME)

    @Before
    @After
    fun clean() {
        oldLog.delete()
        DebugLogFile.location(context).delete()
        File(context.cacheDir, "drive-list").deleteRecursively()
        DriveCopyProtocol.listDir(context).deleteRecursively()
        DriveCopyProtocol.resetOldListSweepForTest()
    }

    private fun File.isUnder(dir: File) = canonicalPath.startsWith(dir.canonicalPath + File.separator)

    @Test
    fun `the debug log is in noBackupFilesDir, not under cacheDir`() {
        val log = DebugLogFile.location(context)
        assertFalse("${log.path} is under cacheDir", log.isUnder(context.cacheDir))
        assertTrue(log.isUnder(context.noBackupFilesDir))
        assertEquals(DebugLogFile.NAME, log.name)
    }

    @Test
    fun `the copier's list file folder is not under cacheDir`() {
        val dir = DriveCopyProtocol.listDir(context)
        assertFalse("${dir.path} is under cacheDir", dir.isUnder(context.cacheDir))
        assertTrue(dir.isUnder(context.noBackupFilesDir))
    }

    @Test
    fun `the old log is moved across once, and a second start moves nothing`() {
        oldLog.writeText("line one\nline two\n")
        assertTrue(DebugLogFile.moveOldOnce(context))
        assertFalse("the old file is left in cacheDir", oldLog.exists())
        assertEquals("line one\nline two\n", DebugLogFile.location(context).readText())
        DebugLogFile.location(context).appendText("line three\n")
        assertFalse(DebugLogFile.moveOldOnce(context))
        assertEquals("line one\nline two\nline three\n", DebugLogFile.location(context).readText())
    }

    @Test
    fun `an old log beside a new one is appended, never dropped`() {
        DebugLogFile.location(context).apply { parentFile?.mkdirs() }.writeText("new\n")
        oldLog.writeText("old\n")
        assertTrue(DebugLogFile.moveOldOnce(context))
        assertFalse(oldLog.exists())
        assertEquals("new\nold\n", DebugLogFile.location(context).readText())
    }

    @Test
    fun `the old list folder's leftovers are swept once and the empty folder goes`() {
        val old = File(context.cacheDir, "drive-list").apply { mkdirs() }
        File(old, DriveCopyProtocol.LIST_FILE_PREFIX + "1").apply { writeText("x"); setLastModified(System.currentTimeMillis() - 2 * 60 * 60_000L) }
        assertTrue(DriveCopyProtocol.sweepOldListDirOnce(context))
        assertFalse("the old folder is left behind", old.exists())
        assertFalse("a second sweep in the same process does nothing", DriveCopyProtocol.sweepOldListDirOnce(context))
    }

    @Test
    fun `the copier checks it can write the list folder before it lists (round 2)`() {
        val ours = context.applicationInfo.uid
        assertEquals(null, DriveCopyProtocol.listDirProblem(context, ours))
        assertEquals("the list folder is not ours: the copier runs as another uid", DriveCopyProtocol.listDirProblem(context, ours + 1))
        val dir = DriveCopyProtocol.listDir(context)
        dir.deleteRecursively()
        dir.writeText("a file where the folder should be")
        try {
            val problem = DriveCopyProtocol.listDirProblem(context, ours)
            assertTrue("$problem", problem != null && problem.contains("list folder"))
        } finally {
            dir.delete()
        }
        val handler = G16dSource.text("system/storage/DriveCopyHandler.kt")
        assertTrue(handler.indexOf("DriveCopyProtocol.listDirProblem(context)") in 0 until handler.indexOf("DriveCopyProtocol.listReplyViaFile("))
    }

    @Test
    fun `AppLogger opens the log at the new place, moves the old one first and trims it with the shared cap`() {
        val init = G16dSource.body("utils/AppLogger.kt", "fun init(")
        assertTrue(init, init.contains("DebugLogFile.location("))
        assertTrue(init, init.contains("DebugLogFile.moveOldOnce("))
        assertTrue(init, init.contains("DebugLogFile.trim("))
        assertFalse("init still builds the cacheDir path", init.contains("cacheDir"))
        assertTrue(init.indexOf("DebugLogFile.moveOldOnce(") < init.indexOf("lineCount ="))
    }

    @Test
    fun `the copier writes its list into the new folder and sweeps the old one`() {
        val src = G16dSource.text("system/storage/DriveCopyHandler.kt")
        assertTrue(src.contains("DriveCopyProtocol.listDir(context)"))
        assertTrue(src.contains("DriveCopyProtocol.sweepOldListDirOnce(context)"))
        assertFalse(src.contains("File(context.cacheDir, \"drive-list\")"))
    }
}
