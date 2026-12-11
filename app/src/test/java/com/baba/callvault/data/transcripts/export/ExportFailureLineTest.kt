/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts.export

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G12-B (design W3-G12 §3.7, N2-109): a failed export logs the failure's class and the export's size, never the
 * exception's message. An ENOSPC or FileNotFound message holds the path, and the file's name is the call's title.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExportFailureLineTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val original = TranscriptExportFile.log

    @After
    fun tearDown() {
        TranscriptExportFile.log = original
        File(app.cacheDir, "exports").let { if (it.isFile) it.delete() else it.deleteRecursively() }
    }

    @Test
    fun aFailedWriteLogsTheClassAndTheSizeOnly() {
        val lines = mutableListOf<String>()
        TranscriptExportFile.log = { lines += it.render() }
        // The export folder is a FILE: every write under it fails with a FileNotFoundException naming the path.
        File(app.cacheDir, "exports").apply { deleteRecursively(); writeText("x") }
        val result = TranscriptExportFile.writeAll(app, listOf("Call with Sara Cohen.txt" to "hello", "Call with Sara Cohen - summary.txt" to "hi"))
        assertNull(result)
        assertEquals(listOf("Could not write the export: FileNotFoundException (files=2, chars=7)"), lines)
        assertFalse(lines.joinToString(), lines.joinToString().contains("Sara"))
    }
}
