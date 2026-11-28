/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

import com.baba.callvault.guards.GuardKit
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * BabApps #484 F0c round 2 (review H1): the `@SuppressLint` for the hidden-API reflection must sit directly above
 * `internal object BypassedAudioRecord`, the class that does the reflection. A class declared between them takes the
 * annotation and leaves the object unsuppressed, which fails lintDebug.
 */
class BypassedAudioRecordSuppressionSourceTest {

    @Test
    fun theSuppressionSitsDirectlyAboveTheObjectThatDoesTheReflection() {
        val lines = File(GuardKit.mainRoot, "server/BypassedAudioRecord.kt").readLines()
        val at = lines.indexOfFirst { it.startsWith("internal object BypassedAudioRecord") }
        assertEquals("the object declaration moved: update this test", true, at > 0)
        val above = lines[at - 1].trim()
        assertEquals(true, above.startsWith("@SuppressLint("))
        listOf("DiscouragedPrivateApi", "SoonBlockedPrivateApi", "PrivateApi", "BlockedPrivateApi").forEach {
            assertEquals("$above lacks $it", true, above.contains("\"$it\""))
        }
    }
}
