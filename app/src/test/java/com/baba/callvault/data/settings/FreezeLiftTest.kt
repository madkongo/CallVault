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
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G09-A F2 lift (design 3.5): only an owed catch-up lifts, each call is handed on on its own, and the window ends in ONE commit. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FreezeLiftTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val raw get() = app.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)
    private val noReschedule: suspend (Context) -> Unit = {}

    @Before
    fun clear() { raw.edit().clear().commit() }

    private fun owed() { raw.edit().putLong("freeze_since", 100L).putLong("freeze_until", 200L).putBoolean("freeze_reviewed", true).putBoolean("freeze_catchup", true).commit() }

    private fun entry(name: String, modified: Long, uri: String? = "content://x/$name") = RecordingEntry(displayName = name, localUri = uri, lastModified = modified, origin = RecordingOrigin.RECORDED)

    @Test
    fun `nothing is lifted unless the catch-up is owed`() = runBlocking {
        raw.edit().putLong("freeze_since", 100L).putBoolean("freeze_reviewed", true).commit()
        assertNull(FreezeLift.finishIfOwed(app))
        assertEquals(100L, raw.all["freeze_since"])
    }

    @Test
    fun `a filter that is unreadable again keeps the window`() = runBlocking {
        owed()
        raw.edit().putInt("ignore_contacts_mode_incoming", 1).commit()
        assertNull(FreezeLift.finishIfOwed(app))
        assertEquals(true, raw.all["freeze_catchup"])
    }

    @Test
    fun `every call from the window on is handed on once and the window ends in one commit after the last one`() = runBlocking {
        owed()
        val seen = ArrayList<String>()
        val windowDuring = ArrayList<Boolean>()
        val count = FreezeLift.lift(
            app, AppPreferences(app),
            listOf(entry("a.ogg", 150L), entry("old.ogg", 50L), entry("b.m4a", 300L), entry("nolocal.ogg", 400L, uri = null)),
            since = 100L,
            handOff = { _, name, _: Uri, _ -> seen += name; windowDuring += raw.all.containsKey("freeze_catchup") },
            afterHandOffs = noReschedule,
        )
        assertEquals(2, count)
        assertEquals(listOf("a.ogg", "b.m4a"), seen)
        assertEquals("the window stays until the last hand-off", listOf(true, true), windowDuring)
        assertTrue(DistributionFreeze.WINDOW_KEYS.none { raw.all.containsKey(it) })
    }

    @Test
    fun `one call that cannot be handed on does not stop the others and keeps the window for the next start`() = runBlocking {
        owed()
        val seen = ArrayList<String>()
        val count = FreezeLift.lift(
            app, AppPreferences(app), listOf(entry("a.ogg", 150L), entry("bad.ogg", 160L), entry("c.ogg", 170L)), since = 100L,
            handOff = { _, name, _: Uri, _ -> if (name == "bad.ogg") error("boom"); seen += name },
            afterHandOffs = noReschedule,
        )
        assertNull("a call was not handed on, so the lift is not done", count)
        assertEquals(listOf("a.ogg", "c.ogg"), seen)
        assertEquals("the window is kept so the next start finishes it", true, raw.all["freeze_catchup"])
    }
}
