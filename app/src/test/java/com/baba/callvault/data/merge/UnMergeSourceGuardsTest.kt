/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.merge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Source-text guards for two small facts about the un-merge change (BabApps #582, review round 3), each with a sample that must trip it. */
class UnMergeSourceGuardsTest {

    private fun source(path: String): String =
        File(listOf(File("."), File("app")).first { File(it, "src/main/java/com/baba/callvault").isDirectory }, "src/main/java/com/baba/callvault/$path").readText()

    private fun unMergeCondition(src: String): String? =
        Regex("""onUnMerge\s*=\s*if\s*\(([^)]*)\)""").find(src)?.groupValues?.get(1)

    @Test
    fun `the home screen offers un-merge on a call only when no merge or un-merge holds it`() {
        val condition = unMergeCondition(source("ui/screens/HomeScreen.kt"))

        assertTrue("the un-merge entry in the call page is gated: $condition", condition != null && condition.contains("MergeGuard.protectedNames"))
    }

    @Test
    fun `the entry guard trips on the ungated shape`() {
        assertFalse(unMergeCondition("onUnMerge = if (item.displayName in mergedCounts) {")!!.contains("MergeGuard.protectedNames"))
        assertTrue(unMergeCondition("onUnMerge = if (item.displayName in mergedCounts && item.displayName !in MergeGuard.protectedNames.value) {")!!.contains("MergeGuard.protectedNames"))
    }

    /** The KDoc block directly above the enum constant [constant]. */
    @Test fun noRetirement() {
        val code = source("data/merge/MergeService.kt")
        listOf("removeName(", "deleteParts(", "deleteDocument(", "publishAndRetire(", "rollback(").forEach {
            org.junit.Assert.assertFalse(it,code.contains(it))
        }
    }
}
