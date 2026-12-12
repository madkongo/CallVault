package com.baba.callvault.system.storage

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #157: the storage review lists what retention leaves alone, and "these are mine" adopts only what the user ticked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnprovenReviewTest {

    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val builtIn = "20240101_101010.000+0200_in_0501111111.ogg"

    private fun row(name: String, origin: RecordingOrigin, size: Long = 100L) =
        RecordingEntry(name, localUri = "content://x/$name", localSizeBytes = size, lastModified = 5L, origin = origin)

    @Test
    fun `the list is exactly what the sweep would leave alone, an import and an own recording excluded`() {
        val rows = listOf(
            row("a.ogg", RecordingOrigin.FOUND), row("b.ogg", RecordingOrigin.DRIVE_SEEN), row("Recording_20240305_142210.m4a", RecordingOrigin.LEGACY),
            row(builtIn, RecordingOrigin.LEGACY), row("merged.m4a", RecordingOrigin.FOUND), row("c.ogg", RecordingOrigin.RECORDED),
            row("20260804_101010.123+0300_import_Standup.m4a", RecordingOrigin.FOUND),
        )

        val names = UnprovenReview.unprovenOf(rows, mergedNames = setOf("merged.m4a")).map { it.displayName }

        assertEquals(setOf("a.ogg", "b.ogg", "Recording_20240305_142210.m4a"), names.toSet())
    }

    @Test
    fun `confirming marks only the ticked rows that are still unproven`(): Unit = runBlocking {
        dao.upsert(row("a.ogg", RecordingOrigin.FOUND))
        dao.upsert(row("b.ogg", RecordingOrigin.LEGACY))
        dao.upsert(row("own.ogg", RecordingOrigin.RECORDED))
        dao.upsert(row("pending.ogg", RecordingOrigin.UNKNOWN))
        dao.upsert(row("untouched.ogg", RecordingOrigin.FOUND))

        val changed = UnprovenReview.confirm(context, listOf("a.ogg", "b.ogg", "own.ogg", "pending.ogg", "gone.ogg"))

        assertEquals(2, changed)
        assertEquals(RecordingOrigin.CONFIRMED, dao.findByName("a.ogg")!!.origin)
        assertEquals(RecordingOrigin.CONFIRMED, dao.findByName("b.ogg")!!.origin)
        assertEquals("an own writer's row is not rewritten", RecordingOrigin.RECORDED, dao.findByName("own.ogg")!!.origin)
        assertEquals("the drain's UNKNOWN row is not rewritten", RecordingOrigin.UNKNOWN, dao.findByName("pending.ogg")!!.origin)
        assertEquals("nothing the user did not tick is adopted", RecordingOrigin.FOUND, dao.findByName("untouched.ogg")!!.origin)
    }

    @Test
    fun `a confirmed file is then swept like an own recording, and a long list is written in chunks`(): Unit = runBlocking {
        val names = (1..(UnprovenReview.CHUNK * 2 + 5)).map { "f$it.ogg" }
        names.forEach { dao.upsert(row(it, RecordingOrigin.FOUND)) }

        assertEquals(names.size, UnprovenReview.confirm(context, names))

        assertTrue(dao.getAll().all { RetentionPolicy.isOursToSweep(it, emptySet()) })
        assertTrue(UnprovenReview.list(context)!!.isEmpty())
    }

    @Test
    fun `confirming lowers the stored count and size by what was confirmed`(): Unit = runBlocking {
        dao.upsert(row("a.ogg", RecordingOrigin.FOUND, 100L))
        dao.upsert(row("b.ogg", RecordingOrigin.FOUND, 300L))
        UnprovenKept.record(context, 3, 450L) // two rows and one rowless 50 B file, as a sweep counted them

        UnprovenReview.confirm(context, listOf("a.ogg"))

        assertEquals(UnprovenKept.Counts(2, 350L), UnprovenKept.read(context))
    }
}
