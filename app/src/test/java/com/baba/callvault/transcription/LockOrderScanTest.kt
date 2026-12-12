/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/** G10 §2.3: the lock order is permit, then NativeBackendGate, in both engines (the scan's tripping samples are in HeavyModelPermitTest). */
class LockOrderScanTest {

    @Test
    fun `the lock order is permit then NativeBackendGate, in every main source file`() {
        val main = File("src/main/java")
        val violations = main.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .flatMap { file -> LockOrderScan.violations(file.readText()).map { "${file.name}: $it" } }
            .toList()

        assertEquals(emptyList<String>(), violations)
    }

}
