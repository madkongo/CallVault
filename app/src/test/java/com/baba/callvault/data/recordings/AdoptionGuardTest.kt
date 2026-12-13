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
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.merge.AdoptionGuard
import com.baba.callvault.data.merge.TestHolds
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.ui.common.OpenByName
import com.baba.callvault.utils.safelog.SafeLine
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * BabApps #582 round 6: the adoption guard at the two sites that make rows from a listing (the seed, T8; the rescan add, T39), and the
 * open-by-name refusal (T38, N2). All through the production entry points; only the world is faked (the provider, the frame count).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AdoptionGuardTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val authority = "busy.guards"
    private val merged = "20240101_100000.000+0200_in_0501111111.ogg"
    private val part = "20240101_101010.000+0200_in_0502222222.ogg"
    private val held = "20240101_102020.000+0200_in_0503333333.ogg"
    private val free = "20240101_103030.000+0200_in_0504444444.ogg"
    private val lines = CopyOnWriteArrayList<String>()
    private val defaultFrames = AdoptionGuard.framesOf

    private fun uri(root: String, name: String): Uri = "content://$authority/tree/$root/document/$root%2F$name".toUri()

    private fun found(name: String) =
        RecordingEntry(name, localUri = uri("dev", name).toString(), localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED)

    @Before
    fun setUp(): Unit = runBlocking {
        TwoFoldersProvider.reset()
        Robolectric.setupContentProvider(TwoFoldersProvider::class.java, authority)
        AppPreferences(context).apply {
            setRecordingFolderUri("content://$authority/tree/dev".toUri())
            setDriveFolderUri("content://$authority/tree/drive".toUri())
        }
        TestHolds.reset()
        AdoptionGuard.resetForTest()
        mockkObject(CallEndLog)
        every { CallEndLog.record(any(), any()) } answers { lines += secondArg<SafeLine>().render() }
        TwoFoldersProvider.files += listOf("dev/$merged")
        dao.upsert(RecordingEntry(merged, localUri = uri("dev", merged).toString(), localSizeBytes = 200L, lastModified = 1_000L, origin = RecordingOrigin.MERGED))
        RecordingDatabase.get(context).mergePartDao().insertAll(
            listOf(MergePartEntry(merged, 0, part, 0, PART_FRAMES, 0L, 1_000_000L, 1_000L, 0L, 0L)),
        )
    }

    @After
    fun tearDown(): Unit = runBlocking {
        AdoptionGuard.framesOf = defaultFrames
        unmockkAll()
        TestHolds.reset()
        AdoptionGuard.resetForTest()
    }

    private fun rescan() = runBlocking {
        mockkObject(SafHelper)
        every { SafHelper.isFolderValid(any(), any()) } returns true
        DeviceFolderRescan.run(context)
    }

    @Test
    fun `T8 a seed batch leaves out a hidden merge part and a call a run holds, and says how many`() = runBlocking {
        val claim = TestHolds.hold(context, listOf(held))
        try {
            RecordingsRepository.seedBatchUnlessTrashed(context, listOf(found(part), found(held), found(free)))
        } finally {
            TestHolds.release(context, claim)
        }

        assertNull("a hidden part gets no row (it would un-hide the part)", dao.findByName(part))
        assertNull("a call a run holds gets no row", dao.findByName(held))
        assertNotNull("sanity: a free name is seeded", dao.findByName(free))
        assertTrue("$lines", lines.any { it.contains("2 name(s) held by a merge or hidden as merge parts were left out") })
    }

    @Test
    fun `T39 a file under a hidden part's name is added only when it is the whole part, and a partial one is told once`() = runBlocking {
        TwoFoldersProvider.files += listOf("dev/$part")
        var frames: Int? = PART_FRAMES - 1
        AdoptionGuard.framesOf = { _, _ -> frames }

        rescan()
        rescan()

        assertNull("a partial file is not adopted as the part", dao.findByName(part))
        assertEquals("$lines", 1, lines.count { it.contains("is not the whole part") })

        frames = PART_FRAMES
        rescan()

        assertNotNull("the whole part is that call back, and is adopted", dao.findByName(part))
    }

    @Test
    fun `T38 a call a run holds is not opened by name and the person is told, and a free call opens`() = runBlocking {
        val claim = TestHolds.hold(context, listOf(held))
        try {
            assertFalse("a held call is not opened", OpenByName.mayOpen(context, held))
            assertEquals(context.getString(R.string.merge_failed_unmerge_running), ShadowToast.getTextOfLatestToast())
        } finally {
            TestHolds.release(context, claim)
        }

        assertTrue("sanity: a free call opens", OpenByName.mayOpen(context, free))
        assertTrue("$lines", lines.any { it.contains("skipped: a merge or un-merge holds this call") })
    }

    @Test
    fun `Home opens a recording asked for by name only through OpenByName`() {
        val src = File(listOf(File("."), File("app")).first { File(it, "src/main/java/com/baba/callvault").isDirectory },
            "src/main/java/com/baba/callvault/ui/screens/HomeScreen.kt").readText()
        assertTrue(src.contains("OpenByName.mayOpen(context, pending)) playbackFor = pending"))
        assertFalse("no other path sets the playback screen from the by-name queue", src.contains("            playbackFor = pending\n"))
    }

    private companion object {
        const val PART_FRAMES = 100
    }
}
