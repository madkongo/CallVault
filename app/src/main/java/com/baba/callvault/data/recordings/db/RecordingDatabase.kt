/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.baba.callvault.data.GuardedOpenHelperFactory
import com.baba.callvault.data.SchemaGuard

/**
 * Room database hosting CallVaultApplication's recordings catalog. Single process. A plain process-wide singleton ([get]) since
 * there is no DI container in the app.
 *
 * Every version step is a hand-written migration in [ALL_MIGRATIONS] (RecordingDatabaseMigrationChainTest fails on a gap), and there
 * is NO destructive fallback (G17-C, N2-047; NoDestructiveFallbackTest). Room applies a destructive fallback to a downgrade too, so
 * an older build would have dropped every table, including what no folder walk can rebuild: the merge manifests ([MIGRATION_2_3]),
 * the pending user deletes and the repair queue. A file written by a newer schema now fails to open and is KEPT, like transcripts.db:
 * [SchemaGuard] refuses it before Room is built, and [GuardedOpenHelperFactory] refuses it at open if the pre-read could not judge it.
 * The newer build opens it again intact.
 */
@Database(entities = [RecordingEntry::class, MergePartEntry::class, PendingUserDeleteEntry::class, SidecarCacheEntry::class, RepairPendingEntry::class, RepairSupersededEntry::class, RepairScanStateEntry::class, CatalogMetaEntry::class, DriveCheckBackoffEntry::class, DriveCatchUpEntry::class], version = RecordingDatabase.SCHEMA_VERSION, exportSchema = true)
@androidx.room.TypeConverters(RecordingOriginConverter::class)
abstract class RecordingDatabase : RoomDatabase() {

    abstract fun recordingDao(): RecordingDao

    abstract fun catalogMetaDao(): CatalogMetaDao

    abstract fun driveCheckBackoffDao(): DriveCheckBackoffDao

    abstract fun driveCatchUpDao(): DriveCatchUpDao

    abstract fun mergePartDao(): MergePartDao

    abstract fun pendingUserDeleteDao(): PendingUserDeleteDao

    abstract fun sidecarCacheDao(): SidecarCacheDao

    abstract fun repairDao(): RepairDao

    companion object {

        /**
         * The schema version. Bumping it requires a migration from the previous version in
         * [ALL_MIGRATIONS]; RecordingDatabaseMigrationChainTest fails otherwise (C136). With no destructive fallback, a missing
         * step would make the upgrade fail to open rather than drop the merge manifests.
         */
        const val SCHEMA_VERSION = 10

        /**
         * Adds the remembered length. Additive and nullable, so every existing row keeps its URIs,
         * sizes and timestamp and simply starts with no duration — which is exactly the state that
         * makes it get read once, and only once.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE recordings ADD COLUMN durationSeconds INTEGER")
            }
        }

        /**
         * Adds the merge manifest.
         *
         * A migration rather than a drop, and the one place in this file where the destructive
         * fallback would be genuinely destructive: re-seeding rebuilds the catalog by walking the
         * SAF folders, and no folder walk can tell you where one call ended and the next began
         * inside a merged recording. Losing these rows would leave the audio intact and playable but
         * permanently un-splittable, because merging deletes the originals.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `merge_parts` (" +
                        "`mergedName` TEXT NOT NULL, " +
                        "`position` INTEGER NOT NULL, " +
                        "`partName` TEXT NOT NULL, " +
                        "`frameStart` INTEGER NOT NULL, " +
                        "`frameCount` INTEGER NOT NULL, " +
                        "`startTimeUs` INTEGER NOT NULL, " +
                        "`durationUs` INTEGER NOT NULL, " +
                        "`originalLastModified` INTEGER NOT NULL, " +
                        "`encoderDelayUs` INTEGER NOT NULL, " +
                        "`encoderPaddingUs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`mergedName`, `position`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_merge_parts_partName` ON `merge_parts` (`partName`)")
            }
        }

        /**
         * Adds the device copy's fingerprint (C100): size, modification time and a hash of its first and last 64 KB,
         * which is what tells a file renamed in a file manager from any other file. Additive and nullable: every row keeps
         * everything and simply has none until the background backfill has read its file.
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE recordings ADD COLUMN fingerprint TEXT")
            }
        }

        /**
         * BabApps #431: the pending user deletes (#258), the sidecar read cache, and the stale-Drive-name flag (N2-003).
         * Additive; every row keeps everything.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `pending_user_deletes` (`displayName` TEXT NOT NULL, `createdMs` INTEGER NOT NULL, PRIMARY KEY(`displayName`))")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sidecar_cache` (`docId` TEXT NOT NULL, `lastModified` INTEGER NOT NULL, " +
                        "`size` INTEGER NOT NULL, `starred` INTEGER NOT NULL, `contentKey` TEXT, `tagsHash` INTEGER NOT NULL, PRIMARY KEY(`docId`))"
                )
                db.execSQL("ALTER TABLE recordings ADD COLUMN driveNameStale INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** Every migration the builder registers, in one place so the chain test can read it. */
        /** What a pending user delete covers (round 3): a column with a default, so every old row keeps its meaning (the whole recording). */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE pending_user_deletes ADD COLUMN copyUris TEXT NOT NULL DEFAULT ''")
            }
        }

        /**
         * G02-E2 (BabApps #432): the repair queue of 2.5.1 originals, the superseded mark and the scan's state. Additive; every row
         * keeps everything. A migration, not a drop: a dropped `repair_superseded` would show the unplayable originals again until the
         * sidecars rebuild it, and a dropped queue would forget repairs the user asked for.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `repair_pending` (`originalName` TEXT NOT NULL, `localUri` TEXT NOT NULL, `localSize` INTEGER NOT NULL, " +
                        "`foundAt` INTEGER NOT NULL, `attempts` INTEGER NOT NULL, `stops` INTEGER NOT NULL, `callCancels` INTEGER NOT NULL, " +
                        "`state` TEXT NOT NULL, `repairId` TEXT, `userAsked` INTEGER NOT NULL, PRIMARY KEY(`originalName`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `repair_superseded` (`originalName` TEXT NOT NULL, `originalLocalUri` TEXT, `originalLocalSize` INTEGER, " +
                        "`originalDriveUri` TEXT, `originalDriveSize` INTEGER, `repairedName` TEXT NOT NULL, `repairId` TEXT NOT NULL, " +
                        "`confirmed` INTEGER NOT NULL, `at` INTEGER NOT NULL, `partial` INTEGER NOT NULL, PRIMARY KEY(`originalName`))"
                )
                db.execSQL("CREATE TABLE IF NOT EXISTS `repair_scan_state` (`id` INTEGER NOT NULL, `completedAt` INTEGER, `cursor` TEXT, `passHadUnknown` INTEGER NOT NULL, `restarts` INTEGER NOT NULL, `skipped` TEXT NOT NULL, PRIMARY KEY(`id`))")
            }
        }

        /**
         * G16-B (BabApps #446): the catalog's own facts (`catalog_meta`, with the seed state), the Drive-check back-off
         * (`drive_check_backoff`) and the two Drive-gone marks on each row. Additive; every row keeps everything.
         *
         * The seed state is written HERE for an upgraded install, and only here without a seed: DONE when the catalog already has rows
         * (today's "no-op once rows exist"), NONE when it is empty. A recreated database (the user's set-aside of a newer file, G17-C; a
         * corrupt-file recreate; `pm clear`) has no row, which reads as NONE, so it is seeded again (§3.3, T9).
         */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_7_8_SQL.forEach(db::execSQL)
            }
        }

        internal val MIGRATION_7_8_SQL: List<String> = listOf(
            "CREATE TABLE IF NOT EXISTS `catalog_meta` (`key` TEXT NOT NULL, `value` TEXT NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`key`))",
            "CREATE TABLE IF NOT EXISTS `drive_check_backoff` (`displayName` TEXT NOT NULL, `kind` TEXT NOT NULL, `unknownCount` INTEGER NOT NULL, " +
                "`nextAt` INTEGER NOT NULL, PRIMARY KEY(`displayName`, `kind`))",
            "ALTER TABLE recordings ADD COLUMN driveGoneFirstAt INTEGER",
            "ALTER TABLE recordings ADD COLUMN driveGoneAt INTEGER",
            "INSERT OR REPLACE INTO catalog_meta(`key`, `value`, `updated_at`) SELECT 'seed_state', " +
                "CASE WHEN (SELECT COUNT(*) FROM recordings) > 0 THEN 'DONE' ELSE 'NONE' END, CAST(strftime('%s','now') AS INTEGER) * 1000",
        )

        /**
         * G16-C (BabApps #446): who put each file in the folder (`origin`; every existing row is LEGACY, so files 2.5.1 already catalogued
         * keep 2.5.1's behaviour, M9d), the first of the two Drive sightings (`driveSeenEqualAt`) and the Immediate-mode catch-up's
         * back-off (`drive_catchup`). Additive; every row keeps everything. The SQL default matches the entity's `@ColumnInfo` (L7).
         */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_8_9_SQL.forEach(db::execSQL)
            }
        }

        internal val MIGRATION_8_9_SQL: List<String> = listOf(
            "ALTER TABLE recordings ADD COLUMN origin TEXT NOT NULL DEFAULT 'LEGACY'",
            "ALTER TABLE recordings ADD COLUMN driveSeenEqualAt INTEGER",
            "ALTER TABLE recordings ADD COLUMN driveEvidenceUri TEXT",
            "ALTER TABLE recordings ADD COLUMN driveEvidenceSize INTEGER",
            "ALTER TABLE recordings ADD COLUMN driveEvidenceKind TEXT",
            "ALTER TABLE recordings ADD COLUMN driveEvidenceMtime INTEGER",
            "CREATE TABLE IF NOT EXISTS `drive_catchup` (`displayName` TEXT NOT NULL, `attempts` INTEGER NOT NULL, `nextAt` INTEGER NOT NULL, " +
                "`notifiedEpisode` INTEGER NOT NULL, PRIMARY KEY(`displayName`))",
        )

        /**
         * BabApps #582 (design §10 item 4): each merge part's own origin, so an un-merge restores a foreign call as foreign. Additive and
         * nullable, no data rewrite: a manifest written before v10 reads null, and its parts come back as LEGACY.
         */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_9_10_SQL.forEach(db::execSQL)
            }
        }

        internal val MIGRATION_9_10_SQL: List<String> = listOf("ALTER TABLE merge_parts ADD COLUMN originalOrigin TEXT")

        val ALL_MIGRATIONS: List<Migration> = listOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)

        @Volatile
        private var INSTANCE: RecordingDatabase? = null

        /**
         * The process-wide instance. A file written by a newer CallVault is refused HERE, before Room is built
         * ([SchemaGuard.requireUsable] throws [com.baba.callvault.data.DataFromNewerAppException]); the file is never opened.
         */
        fun get(context: Context): RecordingDatabase {
            SchemaGuard.requireUsable(context, SchemaGuard.Db.RECORDINGS)
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: build(context, "recordings.db").also { INSTANCE = it }
            }
        }

        /** [get], or null when the file is refused (newer than this build, or held; the guard has already logged it). For callers that skip. */
        fun getOrNull(context: Context): RecordingDatabase? =
            if (SchemaGuard.isRefused(context, SchemaGuard.Db.RECORDINGS)) null else get(context)

        /**
         * Runs [block] only while this process has no instance (so no connection) of this database, holding the lock `get()` builds
         * one under: nothing can open the files while [block] moves them (G17-C restore). Null when an instance exists.
         */
        internal fun <T> whileClosed(block: () -> T): T? = synchronized(this) { if (INSTANCE != null) null else block() }

        /**
         * The one builder configuration, so a test opens a file exactly as the app does: every migration, NO destructive fallback
         * (G17-C, N2-047), and the open-time downgrade backstop ([GuardedOpenHelperFactory]).
         */
        internal fun build(context: Context, fileName: String): RecordingDatabase =
            Room.databaseBuilder(context.applicationContext, RecordingDatabase::class.java, fileName)
                .addMigrations(*ALL_MIGRATIONS.toTypedArray())
                .openHelperFactory(GuardedOpenHelperFactory(context, SchemaGuard.Db.RECORDINGS))
                .build()
    }
}
