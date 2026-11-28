/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.testing

import android.content.Context
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.CatalogSeed
import com.baba.callvault.data.recordings.DurationBackfill
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import org.junit.rules.ExternalResource
import java.lang.reflect.Field

/**
 * The process-wide Room databases, and the statics tied to them, start empty for ONE test and are closed after it (BabApps #470).
 *
 * [RecordingDatabase.get] and [TranscriptDatabase.get] are JVM singletons that Robolectric keeps across the test classes of one
 * fork. Rows one class leaves behind fail the next class's "the catalog is empty" (G16-B seed tests -> RecordingNoteTest; G10-B
 * SidecarRenameMarkTest -> OriginalRepairWiringTest, 2026-11-27).
 *
 * - Before each test: an instance an earlier test left open is EMPTIED (every table cleared), not closed: a test's own field
 *   (`private val db = RecordingDatabase.get(context)`) is set when JUnit builds the test, before any rule runs, and must stay usable.
 *   A database that is not open has its file deleted.
 * - After each test: both databases are closed, forgotten and their files deleted, so the next test's `get()` creates a new, empty
 *   database (closing alone is not enough: a reopened file still holds its rows). The known statics are reset both times:
 *   [CatalogSeed.seeding], [DurationBackfill.failedProbes] and [RecordingsRepository.durationProbe].
 *
 * The singletons have no reset seam in production code, so the private `INSTANCE` fields are reached by reflection. A rename makes
 * every test that uses this rule fail at once ([instanceField] throws), never pass silently.
 *
 * Use: `@get:Rule val db = IsolatedDbRule()`.
 */
class IsolatedDbRule : ExternalResource() {

    override fun before() {
        databases.forEach { (cls, file) ->
            val open = current(cls)
            if (open != null) clearOffMainThread(open) else context().deleteDatabase(file)
            deleteAsideFiles(file)
        }
        resetStatics()
    }

    override fun after() = reset()

    companion object {

        /** Each singleton and the file name its `get()` opens (both are private in production code; IsolationRulesTest pins them). */
        internal val databases: List<Pair<Class<out RoomDatabase>, String>> = listOf(
            RecordingDatabase::class.java to "recordings.db",
            TranscriptDatabase::class.java to "transcripts.db",
        )

        private fun context(): Context = ApplicationProvider.getApplicationContext()

        /** Closes, forgets and deletes both databases and resets the known statics. */
        fun reset() {
            databases.forEach { (cls, file) ->
                val field = instanceField(cls)
                synchronized(companionLock(cls)) {
                    (field.get(null) as RoomDatabase?)?.close()
                    field.set(null, null)
                }
                context().deleteDatabase(file)
                deleteAsideFiles(file)
            }
            resetStatics()
        }

        /**
         * G17-C r2: a test's set-aside sets, journals and restore requests (`<file>.<anything>`) are not removed by deleteDatabase and
         * would be offered to the next test's gate. Test isolation only: production never deletes these.
         */
        private fun deleteAsideFiles(file: String) {
            val dir = context().getDatabasePath(file).parentFile ?: return
            dir.listFiles().orEmpty().filter { it.name.startsWith("$file.") }.forEach { it.deleteRecursively() }
        }

        /** "A new process": both instances are closed and forgotten, the files are KEPT, and the guard reads them again. */
        fun newProcess() {
            databases.forEach { (cls, _) ->
                val field = instanceField(cls)
                synchronized(companionLock(cls)) {
                    (field.get(null) as RoomDatabase?)?.close()
                    field.set(null, null)
                }
            }
            com.baba.callvault.data.SchemaGuard.resetForTest()
        }

        /** The open instance of [cls], or null when none is open. */
        internal fun current(cls: Class<out RoomDatabase>): RoomDatabase? = instanceField(cls).get(null) as RoomDatabase?

        private fun resetStatics() {
            CatalogSeed.resetForTest()
            // G17-C: the schema guard's once-per-process verdicts describe files this rule just deleted.
            com.baba.callvault.data.SchemaGuard.resetForTest()
            RecordingsRepository.durationProbe = null
            clearFailedProbeMarks()
        }

        /** [DurationBackfill.failedProbes] has no clear-all; its private map is emptied under its own lock. */
        private fun clearFailedProbeMarks() {
            val marks = DurationBackfill.failedProbes
            val field = marks.javaClass.getDeclaredField("marks").apply { isAccessible = true }
            val map = field.get(marks) as MutableMap<*, *>
            synchronized(map) { map.clear() }
        }

        /** Room refuses `clearAllTables` on the main thread, which a Robolectric test runs on. */
        private fun clearOffMainThread(db: RoomDatabase) {
            var failure: Throwable? = null
            val worker = Thread { runCatching { db.clearAllTables() }.onFailure { failure = it } }
            worker.start()
            worker.join()
            failure?.let { throw AssertionError("IsolatedDbRule: could not empty ${db.javaClass.simpleName}", it) }
        }

        private fun instanceField(cls: Class<out RoomDatabase>): Field =
            runCatching { cls.getDeclaredField("INSTANCE") }.getOrElse {
                throw AssertionError("IsolatedDbRule: ${cls.simpleName} has no INSTANCE field any more; update the rule", it)
            }.apply { isAccessible = true }

        /** `get()` synchronises on the companion object; the reset takes the same lock. */
        private fun companionLock(cls: Class<out RoomDatabase>): Any =
            cls.getDeclaredField("Companion").apply { isAccessible = true }.get(null)
    }
}
