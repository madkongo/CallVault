/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.userdata

import com.baba.callvault.data.transcripts.db.RecordingUserSyncEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #431 section 3: the database against the sidecar. */
class ReconcileRulesTest {

    private fun ledger(rev: Long, sidecarRev: Long, intent: Boolean = false) = RecordingUserSyncEntry("x.ogg", null, rev, sidecarRev, null, 0L, intent)
    private fun present(starred: Boolean, tags: List<String> = emptyList(), key: String? = null, rev: Long = 3) =
        UserRead.Present(UserBlock(key, starred, tags, rev, 0L))

    @Test
    fun `rule 1 - a dirty unstar is not resurrected by a starred sidecar`() {
        // The user unstarred (DB not starred, ledger dirty); the sidecar still says starred.
        val d = ReconcileRules.decide(present(starred = true), ReconcileRules.Db(false, emptySet(), ledger(rev = 5, sidecarRev = 4, intent = true)), null)

        assertFalse("the star is not adopted back", d.adoptStar)
        assertTrue("the DB wins: the sidecar is rewritten", d.rewriteSidecar)
    }

    @Test
    fun `a merely dirty row is not an unstar - the sidecar's star is adopted and the file rewritten`() {
        val d = ReconcileRules.decide(present(starred = true), ReconcileRules.Db(false, setOf("t"), ledger(rev = 5, sidecarRev = 4)), null)

        assertTrue(d.adoptStar)
        assertTrue(d.rewriteSidecar)
    }

    @Test
    fun `a queue row with no revision holds no knowledge, so the sidecar wins`() {
        val d = ReconcileRules.decide(present(starred = true, rev = 9), ReconcileRules.Db(false, emptySet(), ledger(rev = 0, sidecarRev = 0)), null)

        assertTrue(d.adoptStar)
        assertEquals(9L, d.adoptedRev)
    }

    @Test
    fun `rule 2 - with no knowledge in the database the sidecar wins`() {
        val d = ReconcileRules.decide(present(starred = true, tags = listOf("a", "b"), rev = 9), ReconcileRules.Db(false, emptySet(), null), null)

        assertTrue(d.adoptStar)
        assertEquals(setOf("a", "b"), d.adoptTags)
        assertEquals(9L, d.adoptedRev)
        assertFalse(d.rewriteSidecar)
    }

    @Test
    fun `rule 2 - a block with nothing in it is not adopted into an unknown name`() {
        val d = ReconcileRules.decide(present(starred = false), ReconcileRules.Db(false, emptySet(), null), null)

        assertTrue(d.isNoop)
    }

    @Test
    fun `rule 3 - starred in the database and not in the sidecar rewrites the sidecar`() {
        val d = ReconcileRules.decide(present(starred = false), ReconcileRules.Db(true, emptySet(), ledger(3, 3)), null)

        assertFalse(d.adoptStar)
        assertTrue(d.rewriteSidecar)
    }

    @Test
    fun `rule 3 - starred in the sidecar and not in a clean database adopts the star`() {
        // Another phone sharing the Drive folder, or an external edit: the star is adopted, never dropped.
        val d = ReconcileRules.decide(present(starred = true), ReconcileRules.Db(false, setOf("t"), ledger(3, 3)), null)

        assertTrue(d.adoptStar)
    }

    @Test
    fun `rule 3 - tags are the union, each side rewritten as needed`() {
        val d = ReconcileRules.decide(present(starred = false, tags = listOf("a")), ReconcileRules.Db(true, setOf("b"), ledger(3, 3)), null)

        assertEquals(setOf("a"), d.adoptTags)
        assertTrue(d.rewriteSidecar)
    }

    @Test
    fun `rule 3 - agreement changes nothing`() {
        val d = ReconcileRules.decide(present(starred = true, tags = listOf("a")), ReconcileRules.Db(true, setOf("a"), ledger(3, 3)), null)

        assertTrue(d.isNoop)
    }

    @Test
    fun `rule 4 - a content key that is not the file's makes the sidecar ignored for this name`() {
        val d = ReconcileRules.decide(present(starred = true, key = "v1:10:aaa"), ReconcileRules.Db(false, emptySet(), null), fileKey = "v1:10:bbb")

        assertTrue(d.ignored)
        assertFalse(d.adoptStar)
    }

    @Test
    fun `a missing user block is not unstarred - the database star stays and the block is added`() {
        val d = ReconcileRules.decide(UserRead.NoInfo, ReconcileRules.Db(true, emptySet(), ledger(1, 1)), null)

        assertFalse("nothing is removed", d.adoptStar)
        assertTrue("the block is added", d.rewriteSidecar)
    }

    @Test
    fun `no information about an unknown name is no action`() {
        assertTrue(ReconcileRules.decide(UserRead.NoInfo, ReconcileRules.Db(false, emptySet(), null), null).isNoop)
    }

    @Test
    fun `an unreadable sidecar of a recording the database knows is rewritten, so it cannot protect for ever`() {
        val d = ReconcileRules.decide(UserRead.Unreadable("json"), ReconcileRules.Db(true, emptySet(), ledger(1, 1)), null)

        assertTrue(d.rewriteSidecar)
    }
}
