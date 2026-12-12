/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Compose rows hold no deleting decision: every pick goes through [DeletingChangeDecisions] and the only code that
 * writes the deleting values is the one runner that executes its answer. A row that skipped the rule, or wrote on its own,
 * fails here (G09-B r1 repair). The rule itself is [DeletingChangeDecisionsTest].
 */
class DeletingChangeWiringTest {

    private fun source(name: String): String {
        val dirs = listOf("src/main/java/com/baba/callvault/ui/screens", "app/src/main/java/com/baba/callvault/ui/screens")
        return dirs.map { File(it, name) }.first { it.exists() }.readText()
    }
    private val storage = source("SettingsStorageSection.kt")
    private val afterCall = source("SettingsAfterCallRows.kt")
    private fun count(text: String, needle: String) = Regex(Regex.escape(needle)).findAll(text).count()

    @Test fun `each storage deleting row asks the decision, once`() {
        listOf("linkSwitch(", "linkedPeriodPick(", "localPeriodPick(", "drivePeriodPick(", "capPick(").forEach {
            assertEquals("storage rows call $it once", 1, count(storage, "DeletingChangeDecisions.$it"))
        }
        assertEquals(1, count(storage, "DeletingChangeDecisions.confirmWrites("))
        assertEquals(1, count(storage, "DeletingChangeDecisions.isLinkedShown("))
    }

    @Test fun `the storage section writes the deleting values only in its runner`() {
        val writeCalls = Regex("actions\\.(setRetentionLinked|setRetentionLocalDays|setRetentionDriveDays|setStorageCapBytes)\\(").findAll(storage).count()
        assertEquals("one runner line per write kind", 4, writeCalls)
        val runner = storage.substringAfter("fun run(writes").substringBefore("fun handle(")
        assertEquals(4, Regex("actions\\.set").findAll(runner).count())
    }

    @Test fun `Keep to Ask asks before it requests the permission`() {
        val ask = afterCall.indexOf("DeletingChangeDecisions.askModePick(")
        val request = afterCall.indexOf("enabler.request()")
        assertTrue("the question is decided first", ask in 0 until request)
        val pick = afterCall.substring(ask, afterCall.indexOf("AfterCallMode.KEEP ->", ask))
        assertTrue("a question pends instead of requesting", pick.contains("if (change != null) pending = change else enabler.request()"))
        val dismiss = afterCall.substringAfter("onDismiss = { pending = null }")
        assertTrue(dismiss.isNotEmpty())
        assertEquals("only Confirm requests the permission, behind the gate", 2, count(afterCall, "enabler.request()"))
        assertEquals(1, count(afterCall, "if (DeletingChangeDecisions.mayProceed(change, DeletingChangeRules.Snapshot.read(prefs))) enabler.request()"))
    }

    @Test fun `unanswered to delete goes through the decision and the gate`() {
        assertEquals(1, count(afterCall, "DeletingChangeDecisions.unansweredPick("))
        assertEquals(1, count(afterCall, "DeletingChangeDecisions.mayProceed(change, DeletingChangeRules.Snapshot.read(prefs))) {"))
    }
}
