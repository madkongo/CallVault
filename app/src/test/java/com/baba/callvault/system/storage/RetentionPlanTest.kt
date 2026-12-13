/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.system.storage.RetentionPlan.Facts
import com.baba.callvault.system.storage.RetentionPlan.Settings
import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps #157 round 4: ONE pure answer to "what would the next clean-up remove", used by the sweep and by the review's second step. */
class RetentionPlanTest {
    private val day = 24L * 60L * 60L * 1000L
    private val now = 1_754_300_000_000L

    private fun row(name: String, at: Long, size: Long = 500L, origin: RecordingOrigin = RecordingOrigin.RECORDED, drive: Boolean = false) =
        RecordingEntry(
            name, localUri = "content://x/$name", driveUri = if (drive) "content://d/$name" else null, localSizeBytes = size,
            driveSizeBytes = if (drive) size else null, lastModified = at, origin = origin,
        )

    private fun settings(local: Int = 0, drive: Int = 0, cap: Long = 0L, target: StorageTarget = StorageTarget.LOCAL, provable: Boolean = false) =
        Settings(local, drive, cap, target, now, sizesTrusted = true, assumeDriveCopyProvable = provable)

    @Test
    fun `device-only with a cap, marking a file makes its bytes count and the oldest own recordings go for good`() {
        val own1 = row("own1.ogg", at = 10L)
        val own2 = row("own2.ogg", at = 20L)
        val stranger = row("stranger.ogg", at = 30L, origin = RecordingOrigin.FOUND)
        val cap = settings(cap = 1000L)

        val asIs = RetentionPlan.plan(Facts(listOf(own1, own2, stranger), emptySet()), cap)
        val marked = RetentionPlan.plan(Facts(listOf(own1, own2, stranger.copy(origin = RecordingOrigin.CONFIRMED)), emptySet()), cap)

        assertEquals(emptySet<String>(), asIs.lastCopy)
        assertEquals("1500 B over a 1000 B cap: the oldest own recording is the last copy and goes", setOf("own1.ogg"), marked.lastCopy)
        assertEquals(emptySet<String>(), marked.phoneCopyOnly)
    }

    @Test
    fun `both-mode, only the phone copies go, the Drive copy stays`() {
        val a = row("a.ogg", at = 10L, drive = true)
        val b = row("b.ogg", at = 20L, drive = true)
        val outcome = RetentionPlan.plan(Facts(listOf(a, b), emptySet()), settings(cap = 500L, target = StorageTarget.BOTH, provable = true))

        assertEquals(setOf("a.ogg"), outcome.phoneCopyOnly)
        assertEquals(emptySet<String>(), outcome.lastCopy)
    }

    @Test
    fun `a file with a keep mark is not counted, by age or by the cap`() {
        val old = row("old.ogg", at = 1L)
        val older = row("older.ogg", at = 0L + 1L)
        val facts = Facts(listOf(old, older), emptySet(), keptLocal = setOf("old.ogg"))

        assertEquals(setOf("older.ogg"), RetentionPlan.plan(facts, settings(local = 30)).lastCopy)
        assertEquals(setOf("older.ogg"), RetentionPlan.plan(facts, settings(cap = 600L)).lastCopy)
    }

    @Test
    fun `a trashed row is not aged out, and an import is never aged out`() {
        val trashed = row("trashed.ogg", at = 1L)
        val import = row("20260804_101010.123+0300_import_Standup.m4a", at = 1L, origin = RecordingOrigin.IMPORTED)

        val outcome = RetentionPlan.plan(Facts(listOf(trashed, import), emptySet(), trashedNames = setOf("trashed.ogg")), settings(local = 30))

        assertEquals(emptySet<String>(), outcome.lastCopy)
    }

    @Test
    fun `age and cap together, a recording the age pass removed no longer counts toward the cap`() {
        val expired = row("expired.ogg", at = 1L)
        val recent1 = row("recent1.ogg", at = now - day)
        val recent2 = row("recent2.ogg", at = now - day + 5L)

        val outcome = RetentionPlan.plan(Facts(listOf(expired, recent1, recent2), emptySet()), settings(local = 30, cap = 1000L))

        assertEquals(setOf("expired.ogg"), outcome.lastCopy)
    }

    @Test
    fun `an unproven row is never removed`() {
        val outcome = RetentionPlan.plan(Facts(listOf(row("f.ogg", 1L, origin = RecordingOrigin.FOUND)), emptySet()), settings(local = 30, cap = 1L))

        assertEquals(RetentionPlan.Outcome(), outcome)
    }

}
