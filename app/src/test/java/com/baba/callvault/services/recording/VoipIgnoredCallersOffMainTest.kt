/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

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
import com.baba.callvault.data.AppPreferences.IgnoreContactsMode
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.services.call.RuleInputs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * G03-A §2.5 (N2-032) and §3.3 (N2-051, the app-call half): the ignore check after the capture opened, off the main
 * thread. The contacts read is bounded and a filtered query, never a scan of every contact; a missing permission records
 * and says which rule it could not apply, with G03-B's RuleInputs line.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipIgnoredCallersOffMainTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    /** A contacts provider whose name filter answers [names], after [delayMs]. */
    class FakeContacts : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor {
            queried += uri.toString()
            if (delayMs > 0) Thread.sleep(delayMs)
            return MatrixCursor(arrayOf(ContactsContract.Contacts.DISPLAY_NAME)).apply { names.forEach { addRow(arrayOf(it)) } }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0

        companion object {
            @Volatile var names: List<String> = emptyList()
            @Volatile var delayMs = 0L
            val queried = java.util.Collections.synchronizedList(mutableListOf<String>())
        }
    }

    @Before fun setUp() {
        BoundedCall.forgetForTest()
        FakeContacts.names = emptyList(); FakeContacts.delayMs = 0; FakeContacts.queried.clear()
        Robolectric.buildContentProvider(FakeContacts::class.java).create(ContactsContract.AUTHORITY)
        val prefs = AppPreferences(app)
        prefs.setVoipApplyIgnoredContactsEnabled(true)
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ALL)
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
    }

    @Test fun `ignore ALL - a saved contact's name is ignored, read through the name filter`() {
        FakeContacts.names = listOf("Dana Levi")
        val r = VoipIgnoredCallers.checkOffMain(app, "Dana Levi")
        assertTrue(r.lines.toString(), r.ignored)
        assertTrue(FakeContacts.queried.toString(), FakeContacts.queried.any { it.contains("filter") })
    }

    @Test fun `ignore ALL - a name the filter does not return is recorded`() {
        FakeContacts.names = listOf("Dana Levin")
        assertFalse(VoipIgnoredCallers.checkOffMain(app, "Dana Levi").ignored)
    }

    @Test fun `a contacts read past 800 ms records and says so`() {
        FakeContacts.names = listOf("Dana Levi")
        FakeContacts.delayMs = 3_000
        val t0 = System.nanoTime()
        val r = VoipIgnoredCallers.checkOffMain(app, "Dana Levi")
        val took = (System.nanoTime() - t0) / 1_000_000
        assertFalse(r.ignored)
        assertTrue("took $took ms", took < 2_500)
        assertTrue(r.lines.toString(), r.lines.any { it.contains("did not finish") })
    }

    @Test fun `no contacts permission under ignore ALL records and names the rule it could not apply (N2-051)`() {
        shadowOf(app).denyPermissions(Manifest.permission.READ_CONTACTS)
        val r = VoipIgnoredCallers.checkOffMain(app, "Dana Levi")
        assertFalse(r.ignored)
        assertTrue(r.lines.toString(), r.lines.any { it.contains(RuleInputs.Missing.CONTACTS.line) })
    }

    @Test fun `switched off, nothing is read and nothing is said`() {
        AppPreferences(app).setVoipApplyIgnoredContactsEnabled(false)
        val r = VoipIgnoredCallers.checkOffMain(app, "Dana Levi")
        assertFalse(r.ignored)
        assertEquals(emptyList<String>(), r.lines)
        assertTrue(FakeContacts.queried.isEmpty())
    }

    @Test fun `the full contact list is never scanned`() {
        val src = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
            .resolve("com/baba/callvault/services/recording/VoipIgnoredCallers.kt").readText()
        assertFalse(src.contains("Contacts.CONTENT_URI,"))
        assertTrue(src.contains("Contacts.CONTENT_FILTER_URI"))
    }
}
