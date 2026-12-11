/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G16 §0 / H-23: the rescue's always-on lines carry a file's safe name, never the raw one (CutOffRescueWorker's hand-off lines
 * printed `'$fileName'`, the contact name included).
 */
class RescueLogLinesTest {
    @Test
    fun `no always-on line in the rescue, the after-save step or the publish prints a raw file name`() {
        val files = listOf("system/storage/CutOffRescueWorker.kt", "system/storage/SavedCallSteps.kt", "system/storage/StagedPublish.kt",
            "system/storage/StagingLeftoverSweep.kt", "system/storage/WaitingRecovery.kt")
        val raw = Regex("""CallEndLog\.record\([^\n]*\$\{?(fileName|name|displayName)\b""")
        val found = files.mapNotNull { f -> java.io.File(GuardKit.mainRoot, f).takeIf { it.isFile } }
            .flatMap { file -> file.readLines().withIndex().filter { raw.containsMatchIn(it.value) }.map { "${file.name}:${it.index + 1}" } }
        assertEquals(emptyList<String>(), found)
    }
}
