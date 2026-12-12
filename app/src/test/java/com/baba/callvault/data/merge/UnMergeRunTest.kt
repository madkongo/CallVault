/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.merge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The run registry and journal behind un-merge (BabApps #582): own folders, one run per call, a journal that survives a death. */
class UnMergeRunTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val files get() = tmp.root

    @Test
    fun `two runs for different calls get different working folders and neither removes the other's`() {
        val first = UnMergeRun.begin(files, "one.m4a")!!
        File(first.folder, "part.m4a").writeBytes(ByteArray(3))
        val second = UnMergeRun.begin(files, "two.m4a")!!

        assertNotEquals(first.folder, second.folder)
        assertTrue("the second run starting must not touch the first run's cut part", File(first.folder, "part.m4a").isFile)
        assertEquals(0, second.sweptFolders)
        UnMergeRun.end(first)
        UnMergeRun.end(second)
        assertFalse(first.folder.exists() || second.folder.exists())
    }

    @Test
    fun `a second run for the same call is refused until the first ends`() {
        val first = UnMergeRun.begin(files, "same.m4a")!!

        assertNull(UnMergeRun.begin(files, "same.m4a"))
        UnMergeRun.end(first)
        val again = UnMergeRun.begin(files, "same.m4a")
        assertNotNull(again)
        UnMergeRun.end(again!!)
    }

    @Test
    fun `a folder of a run that is not running is swept and counted`() {
        File(files, "unmerge/old-run").mkdirs()
        File(files, "unmerge/old-run/x").writeBytes(ByteArray(1))

        val run = UnMergeRun.begin(files, "sweep.m4a")!!

        assertEquals(1, run.sweptFolders)
        assertFalse(File(files, "unmerge/old-run").exists())
        UnMergeRun.end(run)
    }

    @Test
    fun `what a run published is known to the next run for the same call until the journal is cleared`() {
        val first = UnMergeRun.begin(files, "journal.m4a")!!
        first.recordPublished("a.m4a", "content://x/a")
        first.recordPublished("b.m4a", "content://x/b")
        UnMergeRun.end(first) // a death: the journal stays

        val second = UnMergeRun.begin(files, "journal.m4a")!!
        assertEquals(mapOf("a.m4a" to "content://x/a", "b.m4a" to "content://x/b"), second.earlierPublished)
        second.clearJournal()
        UnMergeRun.end(second)

        val third = UnMergeRun.begin(files, "journal.m4a")!!
        assertTrue(third.earlierPublished.isEmpty())
        UnMergeRun.end(third)
    }

    @Test
    fun `a torn last journal line and a journal of another call are ignored`() {
        val first = UnMergeRun.begin(files, "torn.m4a")!!
        first.recordPublished("a.m4a", "content://x/a")
        val journal = File(files, "unmerge-journal").listFiles()!!.single()
        journal.appendText("b.m4a\tcontent://x/") // no end of line: the process died mid-write
        UnMergeRun.end(first)

        val other = UnMergeRun.begin(files, "other.m4a")!!
        assertTrue("another call's journal is not read", other.earlierPublished.isEmpty())
        UnMergeRun.end(other)
        val again = UnMergeRun.begin(files, "torn.m4a")!!
        assertEquals(mapOf("a.m4a" to "content://x/a"), again.earlierPublished)
        UnMergeRun.end(again)
    }

    @Test
    fun `a name or uri with a line break is never written, so one line can never name two parts`() {
        val run = UnMergeRun.begin(files, "breaks.m4a")!!
        run.recordPublished("a\n.m4a", "content://x/a")
        run.recordPublished("b.m4a", "content://x/\tb")
        UnMergeRun.end(run)

        val next = UnMergeRun.begin(files, "breaks.m4a")!!
        assertTrue(next.earlierPublished.isEmpty())
        UnMergeRun.end(next)
    }

    @Test
    fun `a failure while starting leaves nothing claimed, so the next start is not refused as busy`() {
        File(files, "unmerge").writeBytes(ByteArray(1)) // a FILE where the working folder must go: creating the run folder fails

        val failed = runCatching { UnMergeRun.begin(files, "leak.m4a") }

        assertTrue(failed.isFailure)
        assertFalse(CallBusy.isBusy("leak.m4a"))
        File(files, "unmerge").delete()
        val again = UnMergeRun.begin(files, "leak.m4a")
        assertNotNull(again)
        UnMergeRun.end(again!!)
    }

    @Test
    fun `starting and ending runs on many threads never removes a live run's folder`() {
        val problems = java.util.concurrent.CopyOnWriteArrayList<String>()
        val threads = (0 until 8).map { t ->
            Thread {
                repeat(60) { n ->
                    val run = UnMergeRun.begin(files, "stress-$t-$n.m4a") ?: return@repeat
                    File(run.folder, "part").writeBytes(ByteArray(1))
                    Thread.yield()
                    if (!File(run.folder, "part").isFile) problems += "folder of ${run.id} was removed while it ran"
                    UnMergeRun.end(run)
                }
            }.also { it.start() }
        }
        threads.forEach { it.join() }

        assertTrue(problems.toString(), problems.isEmpty())
    }

    @Test
    fun `the merged calls with a record are listed and the record names its call`() {
        val run = UnMergeRun.begin(files, "pending-one.m4a")!!
        run.recordPublished("a.m4a", "content://x/a")
        UnMergeRun.end(run)

        assertEquals(listOf("pending-one.m4a"), UnMergeRun.pendingNames(files))
        assertTrue(UnMergeRun.dropJournal(files, "pending-one.m4a"))
        assertTrue(UnMergeRun.pendingNames(files).isEmpty())
    }

    @Test
    fun `a note that cannot be written is reported, not thrown`() {
        val run = UnMergeRun.begin(files, "cannot.m4a")!!
        File(files, "unmerge-journal").deleteRecursively()
        File(files, "unmerge-journal").writeBytes(ByteArray(1)) // a file where the journal folder must go

        assertFalse(run.recordPublished("a.m4a", "content://x/a"))
        UnMergeRun.end(run)
    }
}
