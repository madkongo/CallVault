/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.userdata.FakeSidecarFolderIo
import com.baba.callvault.data.userdata.UserBlock
import com.baba.callvault.data.userdata.UserBlockFormat
import com.baba.callvault.data.userdata.UserRead
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G02-E2 (design §5c step 5): `RecordingSidecars.copyFor` COPIES a 2.5.1 original's `.md` and `.json` to its "(repaired)" copy in
 * the device and Drive folders. Nothing is moved, an existing target is never overwritten, a folder that cannot be listed is
 * "try again" (false), never "nothing to copy", and the copy never inherits the original's `superseded_by`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SidecarCopyForTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val io = FakeSidecarFolderIo()
    private val device = "content://fake.docs/tree/dev"
    private val drive = "content://fake.docs/tree/drive"
    private val from = "c.m4a"
    private val to = "c (repaired).m4a"
    private val marked = UserBlockFormat.write("""{"direction": "in"}""", UserBlock("v1:1:a", true, listOf("work"), 2, 3, supersededBy = to))

    @Before
    fun setUp() {
        AppPreferences(context).setRecordingFolderUri(Uri.parse(device))
        AppPreferences(context).setDriveFolderUri(Uri.parse(drive))
        io.put(device, from, "audio"); io.put(device, "c.md", "# notes"); io.put(device, "c.json", marked)
        io.put(drive, from, "audio"); io.put(drive, "c.json", marked)
    }

    @Test
    fun `the plan copies only sidecars that exist and whose target does not`() {
        assertEquals(mapOf("c.md" to "c (repaired).md", "c.json" to "c (repaired).json"), RecordingSidecars.copyPlan(listOf(from, "c.md", "c.json"), from, to))
        assertEquals(mapOf("c.json" to "c (repaired).json"), RecordingSidecars.copyPlan(listOf(from, "c.md", "c.json", "c (repaired).md"), from, to))
        assertEquals(emptyMap<String, String>(), RecordingSidecars.copyPlan(listOf(from), from, to))
    }

    @Test
    fun `both folders get the copies, the originals stay, and the json copy carries no mark`() = runBlocking {
        assertTrue(RecordingSidecars.copyFor(context, from, to, io))
        assertEquals("# notes", io.text(device, "c (repaired).md"))
        assertEquals("# notes", io.text(device, "c.md"))
        assertEquals(marked, io.text(device, "c.json"))
        for (folder in listOf(device, drive)) {
            val copy = (UserBlockFormat.read(io.text(folder, "c (repaired).json")) as UserRead.Present).block
            assertNull("the copy never inherits the mark", copy.supersededBy)
            assertTrue(copy.starred)
        }
    }

    @Test
    fun `a Drive folder that cannot be listed is try-again, and the second run adds no duplicate`() = runBlocking {
        io.failFolders += drive
        assertFalse(RecordingSidecars.copyFor(context, from, to, io))
        assertEquals("# notes", io.text(device, "c (repaired).md"))
        io.failFolders.clear()
        assertTrue(RecordingSidecars.copyFor(context, from, to, io))
        assertTrue(io.text(drive, "c (repaired).json") != null)
        assertTrue("no numbered duplicate", io.names(device).none { it.contains("(1)") })
    }

    @Test
    fun `an unreadable sidecar is try-again, never an empty copy`() = runBlocking {
        io.put(device, "c.md", null)
        assertFalse(RecordingSidecars.copyFor(context, from, to, io))
        assertNull(io.text(device, "c (repaired).md"))
    }

    @Test
    fun `a target that already exists is never overwritten`() = runBlocking {
        io.put(device, "c (repaired).md", "mine")
        assertTrue(RecordingSidecars.copyFor(context, from, to, io))
        assertEquals("mine", io.text(device, "c (repaired).md"))
    }
}
