/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G09-A r1 finding 1: the start write-back is pinned to the value the check SAW, not to a value read a moment before the write. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StoredSettingsStartTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val raw get() = app.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)

    @Before
    fun clear() { raw.edit().clear().commit() }

    private fun itemFor(key: String) = StoredSettingsCheck.list(raw.all, 35).first { it.key == key }

    @Test
    fun `an unambiguous reading is written back in the reader's type when nothing moved`() = runBlocking {
        raw.edit().putString("auto_record_incoming", "true").commit()
        val item = itemFor("auto_record_incoming")
        assertTrue(StoredSettingsStart.writeBack(AppPreferences(app), item))
        assertEquals(true, raw.all["auto_record_incoming"])
    }

    @Test
    fun `a value the user changed between the check and the write is never overwritten`() = runBlocking {
        raw.edit().putString("auto_record_incoming", "true").commit()
        val item = itemFor("auto_record_incoming")
        raw.edit().putBoolean("auto_record_incoming", false).commit()
        assertFalse(StoredSettingsStart.writeBack(AppPreferences(app), item))
        assertEquals(false, raw.all["auto_record_incoming"])
    }
}
