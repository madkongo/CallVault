/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.testing.IsolatedDbRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G17-C r3 (Kotlin r2 LOW): androidx.sqlite DELETES the database file when an open fails with an SQLiteException and
 * `allowDataLossOnRecovery` is on. The app's factory forces it off whatever the configuration asks, so no Room setting, now or later,
 * can bring that delete back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GuardedOpenHelperFactoryTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val callback = object : SupportSQLiteOpenHelper.Callback(1) {
        override fun onCreate(db: SupportSQLiteDatabase) = Unit
        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    @Test
    fun `data loss on recovery is always off, even when the configuration asks for it`() {
        var seen: SupportSQLiteOpenHelper.Configuration? = null
        val capture = object : SupportSQLiteOpenHelper.Factory {
            override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
                seen = configuration
                return FrameworkSQLiteOpenHelperFactory().create(configuration)
            }
        }
        val asked = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name("factory-test.db")
            .callback(callback)
            .allowDataLossOnRecovery(true)
            .build()

        GuardedOpenHelperFactory(context, SchemaGuard.Db.RECORDINGS, capture).create(asked)

        val passed = seen
        assertNotNull(passed)
        assertFalse("the factory must never let androidx delete a file on a failed open", passed!!.allowDataLossOnRecovery)
        assertEquals("the rest of the configuration is passed on", "factory-test.db", passed.name)
    }
}
