/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.guards.GuardKit
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #157, 2.5.3 split: nothing in the app lets the user mark an unproven file as their own (that action moved to #594 for 2.6), so no
 * code path writes the CONFIRMED origin. The origin is still READ, so a row written by a later build is understood.
 */
class UnprovenReviewActionRemovedTest {

    private val main = GuardKit.mainRoot
    private val res = File(GuardKit.moduleDir, "src/main/res")

    @Test
    fun `no screen, dialog or view model offers to mark files as the user's own`() {
        assertFalse(File(main, "ui/screens/UnprovenReviewDialog.kt").exists())
        assertFalse(File(main, "ui/viewmodels/UnprovenReviewViewModel.kt").exists())
        assertFalse(G16dSource.text("ui/screens/SettingsStorageSection.kt").contains("UnprovenReview"))
    }

    @Test
    fun `no query writes the CONFIRMED origin`() {
        val dao = G16dSource.text("data/recordings/db/RecordingDao.kt")
        assertFalse(dao.contains("confirmMine"))
        assertFalse(dao.contains("'CONFIRMED'"))
        val writers = GuardKit.mainSources().filter { (_, text) -> text.contains("origin = RecordingOrigin.CONFIRMED") || text.contains("origin = CONFIRMED") }
        assertEquals(writers.map { it.first }.toString(), 0, writers.size)
    }

    @Test
    fun `the CONFIRMED origin is still read as the user's own`() {
        val fileOwnership = G16dSource.text("system/storage/FileOwnership.kt")
        assertTrue(fileOwnership.contains("RecordingOrigin.CONFIRMED"))
        assertTrue(G16dSource.text("system/storage/RetentionPolicy.kt").contains("RecordingOrigin.CONFIRMED"))
    }

    @Test
    fun `no locale keeps a string only the removed review used, and the storage line keeps its three`() {
        val files = res.listFiles { f -> f.isDirectory && f.name.startsWith("values") }!!.map { File(it, "strings_g16d.xml") }.filter { it.exists() }
        assertEquals("the 18 locales", 18, files.size)
        files.forEach { f ->
            val names = Regex("name=\"(g16d_(?:unproven|usage_unproven)[a-z_]*)\"").findAll(f.readText()).map { it.groupValues[1] }.toSet()
            assertEquals(f.parentFile.name, setOf("g16d_usage_unproven", "g16d_usage_unproven_size", "g16d_usage_unproven_limit"), names)
        }
    }
}
