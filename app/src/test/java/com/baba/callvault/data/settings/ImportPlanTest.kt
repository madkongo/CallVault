/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import com.baba.callvault.data.settings.DeletingSettings.Id
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G09-A design §2.3: which deleting settings a file makes stricter, and the retention link as a dependent. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ImportPlanTest {

    private fun file(vararg entries: Pair<String, Pair<String, String>>) =
        """{"app":"CallVault","format":1,"settings":{${entries.joinToString(",") { """"${it.first}":{"type":"${it.second.first}","value":${it.second.second}}""" }}}}"""

    private fun int(key: String, v: Int) = key to ("int" to "$v")
    private fun long(key: String, v: Long) = key to ("long" to "$v")
    private fun str(key: String, v: String) = key to ("string" to "\"$v\"")
    private fun bool(key: String, v: Boolean) = key to ("bool" to "$v")

    private fun ids(plan: SettingsImportPlan) = plan.deleting.map { it.id }

    @Test
    fun `a period that goes from off to a number or to a shorter number is stricter, a longer one is not`() {
        assertEquals(listOf(Id.KEEP_LOCAL), ids(SettingsImportPlan.build(file(int("retention_local_days", 30)), emptyMap())))
        assertEquals(listOf(Id.KEEP_LOCAL), ids(SettingsImportPlan.build(file(int("retention_local_days", 7)), mapOf("retention_local_days" to 30))))
        assertEquals(emptyList<Id>(), ids(SettingsImportPlan.build(file(int("retention_local_days", 60)), mapOf("retention_local_days" to 30))))
        assertEquals(emptyList<Id>(), ids(SettingsImportPlan.build(file(int("retention_local_days", 0)), mapOf("retention_local_days" to 30))))
        assertEquals(listOf(Id.KEEP_DRIVE), ids(SettingsImportPlan.build(file(int("retention_drive_days", 30)), emptyMap())))
    }

    @Test
    fun `a stored value this build cannot read counts as stricter, so it is asked`() {
        val plan = SettingsImportPlan.build(file(int("retention_local_days", 30)), mapOf("retention_local_days" to 30L))
        assertEquals(listOf(Id.KEEP_LOCAL), ids(plan))
    }

    @Test
    fun `the space limit is stricter when it turns on or goes lower`() {
        assertEquals(listOf(Id.SPACE_LIMIT), ids(SettingsImportPlan.build(file(long("storage_cap_bytes", 1L shl 30)), emptyMap())))
        assertEquals(listOf(Id.SPACE_LIMIT), ids(SettingsImportPlan.build(file(long("storage_cap_bytes", 1L shl 20)), mapOf("storage_cap_bytes" to (1L shl 30)))))
        assertEquals(emptyList<Id>(), ids(SettingsImportPlan.build(file(long("storage_cap_bytes", 1L shl 31)), mapOf("storage_cap_bytes" to (1L shl 30)))))
    }

    @Test
    fun `a longer minimum length is stricter and a shorter one is not`() {
        assertEquals(listOf(Id.MIN_LENGTH), ids(SettingsImportPlan.build(file(int("min_duration_seconds", 10)), mapOf("min_duration_seconds" to 5))))
        assertEquals(emptyList<Id>(), ids(SettingsImportPlan.build(file(int("min_duration_seconds", 5)), mapOf("min_duration_seconds" to 10))))
    }

    @Test
    fun `ask and delete-if-unanswered is stricter only as a pair`() {
        val keep = mapOf<String, Any?>("after_call_mode" to "keep", "after_call_unanswered" to "keep")
        assertEquals(emptyList<Id>(), ids(SettingsImportPlan.build(file(str("after_call_mode", "ask")), keep)))
        assertEquals(emptyList<Id>(), ids(SettingsImportPlan.build(file(str("after_call_unanswered", "delete_after_24h")), keep)))
        val both = SettingsImportPlan.build(file(str("after_call_mode", "ask"), str("after_call_unanswered", "delete_after_24h")), keep)
        assertEquals(listOf(Id.ASK_AND_DELETE), ids(both))
        assertEquals(setOf("after_call_unanswered"), both.strictKeys)
    }

    @Test
    fun `turning Ask on while delete-if-unanswered is already stored skips the mode, not the stored half`() {
        val stored = mapOf<String, Any?>("after_call_mode" to "keep", "after_call_unanswered" to "delete_after_24h")
        val plan = SettingsImportPlan.build(file(str("after_call_mode", "ask")), stored)
        assertEquals(listOf(Id.ASK_AND_DELETE), ids(plan))
        assertEquals(setOf("after_call_mode"), plan.strictKeys)
    }

    @Test
    fun `a pair that is already stored is not asked again`() {
        val stored = mapOf<String, Any?>("after_call_mode" to "ask", "after_call_unanswered" to "delete_after_24h")
        assertEquals(emptyList<Id>(), ids(SettingsImportPlan.build(file(str("after_call_mode", "ask")), stored)))
    }

    @Test
    fun `the link is taken only with equal periods and never with a skipped or mismatched one`() {
        val equal = SettingsImportPlan.build(file(bool("retention_linked", true), int("retention_local_days", 30), int("retention_drive_days", 30)), emptyMap())
        assertTrue(equal.accepted.containsKey("retention_linked"))
        val mismatched = SettingsImportPlan.build(file(bool("retention_linked", true), int("retention_local_days", 7), int("retention_drive_days", 30)), emptyMap())
        assertFalse(mismatched.accepted.containsKey("retention_linked"))
        assertTrue(mismatched.skipped.any { it.key == "retention_linked" && it.reason == SettingsSchema.Reason.INCONSISTENT })
        val badPeriod = SettingsImportPlan.build(file(bool("retention_linked", true), int("retention_local_days", -1), int("retention_drive_days", 0)), emptyMap())
        assertFalse(badPeriod.accepted.containsKey("retention_linked"))
        val againstStored = SettingsImportPlan.build(file(bool("retention_linked", true)), mapOf("retention_local_days" to 7, "retention_drive_days" to 30))
        assertFalse(againstStored.accepted.containsKey("retention_linked"))
    }

    @Test
    fun `skipping a period also skips the link that depends on it`() {
        val plan = SettingsImportPlan.build(file(bool("retention_linked", true), int("retention_local_days", 30), int("retention_drive_days", 30)), emptyMap())
        assertTrue("retention_linked" in plan.effectiveSkips(setOf("retention_local_days")))
    }

    @Test
    fun `a file that is not JSON or is far too large is unreadable`() {
        assertTrue(SettingsImportPlan.build("{nope", emptyMap()).parseFailed)
        assertTrue(SettingsImportPlan.build("x".repeat(SettingsImportPlan.MAX_FILE_CHARS + 1), emptyMap()).parseFailed)
    }
}
