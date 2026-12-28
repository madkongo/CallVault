/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.ContactsContract
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.AuthoredName
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingMetadata
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.testing.IsolatedDbRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Date

/**
 * BabApps #572: a contact's name goes into the file name as a path-safe string. Characters a file name or a
 * provider path cannot carry are left out; every name written before still reads back as it did.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ContactNameInFileNameTest {

    // parseName reads the shared recordings database, so the test owns it through the rule like every other test that touches it.
    @get:Rule val isolatedDb = IsolatedDbRule()

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    /** A contacts provider whose PhoneLookup answers [name] for any number. */
    class FakeContacts : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor =
            MatrixCursor(arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME)).apply { name?.let { addRow(arrayOf(it)) } }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0

        companion object { @Volatile var name: String? = null }
    }

    @Before fun setUp() {
        FakeContacts.name = null
        Robolectric.buildContentProvider(FakeContacts::class.java).create(ContactsContract.AUTHORITY)
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
    }

    private val template = "{contact_name}_{phone_number}_{date}_{direction}"

    private fun nameFor(contact: String?, number: String? = "+15551234567"): String {
        FakeContacts.name = contact
        AppPreferences(app).setFileNameTemplate(template)
        return RecordingFileNameFormatter.formatFileName(
            app, RecordingMetadata(rawPhoneNumber = number, direction = RecordingDirection.INCOMING),
            ScrcpyAudioCodec.OPUS, startedAt = Date(1_800_000_000_000L),
        )
    }

    @Test fun `a slash, a colon and the other unsafe characters are left out of the name`() {
        val name = nameFor("AC/DC: \"Best\" <fan>? *|\\")
        assertTrue(name, name.startsWith("ACDC Best fan_"))
        listOf('/', '\\', ':', '*', '?', '"', '<', '>', '|').forEach { assertFalse("$it in $name", it in name) }
    }

    @Test fun `control characters and a trailing dot or space go too`() {
        assertEquals("Dana Levi", RecordingFileNameFormatter.cleanContactName("Dana\u0000 Levi\n. "))
    }

    @Test fun `braces cannot start a tag in the name`() {
        assertEquals("Mom home", RecordingFileNameFormatter.cleanContactName("Mom {home}"))
        assertFalse(nameFor("{cross_country}").contains("false"))
    }

    @Test fun `ordinary names in any script are untouched`() {
        listOf("Dana Levi", "דנה לוי", "李小龙", "José O'Brien-Smith", "Ann 😀", "Dr. Who").forEach {
            assertEquals(it, RecordingFileNameFormatter.cleanContactName(it))
        }
    }

    @Test fun `a name that is nothing but unsafe characters is dropped like a missing one`() {
        val name = nameFor("///")
        assertTrue(name, name.startsWith("+15551234567_"))
    }

    @Test fun `the cleaned name is still recognised as ours and read back`() {
        val name = nameFor("AC/DC")
        assertTrue(name, AuthoredName.isCallVaultName(name, template))
        assertEquals("ACDC", RecordingsRepository.parseName(name).contactName)
    }

    @Test fun `names written before still match and read back the same`() {
        val old = listOf(
            "AC:DC_+15551234567_20261126_194804.850+0000_in.opus",
            "Dana Levi_+15551234567_20261126_194804.850+0000_out.opus",
            "דנה לוי_+15551234567_20261126_194804.850+0000_in.opus",
        )
        old.forEach { assertTrue(it, AuthoredName.isCallVaultName(it, template)) }
        assertEquals("AC:DC", RecordingsRepository.parseName(old[0]).contactName)
        assertEquals("Dana Levi", RecordingsRepository.parseName(old[1]).contactName)
    }
}
