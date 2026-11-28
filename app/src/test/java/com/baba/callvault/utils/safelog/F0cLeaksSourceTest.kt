/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

import com.baba.callvault.guards.GuardKit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * BabApps #484 F0c (design W3-G12B2 §11 leak 1): the Drive sweep's "was copied" text reaches DriveCopyJournal through
 * DriveBackupNotice as its `how`; it named the recording by its file name, which holds the contact. It now names it by its
 * safe name. Read from the source (the sweep needs a live Drive), with the call found by brace matching.
 */
class F0cLeaksSourceTest {

    private fun source(path: String) = File(GuardKit.mainRoot, path).readText()

    @Test
    fun theSweepNamesACopiedRecordingByItsSafeNameOnly() {
        val code = GuardKit.clean(source("system/storage/SyncSweepWorker.kt"))
        val calls = Regex("""DriveBackupNotice\s*\.\s*onDriveReached\s*\(""").findAll(code.masked).toList()
        assertTrue("the sweep no longer tells DriveBackupNotice a copy reached Drive: update this test", calls.isNotEmpty())
        for (m in calls) {
            val open = m.range.last
            val args = code.code.substring(open + 1, GuardKit.matching(code.masked, open))
            assertFalse("a raw file name reaches the journal: $args", Regex("""\$\{?name\b""").containsMatchIn(args))
        }
    }
}
