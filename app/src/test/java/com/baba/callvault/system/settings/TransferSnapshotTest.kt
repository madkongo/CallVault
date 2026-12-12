/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #431 section 5: the settings snapshot that rides a phone move, and the one question it asks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransferSnapshotTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("cv_transfer_snapshot", Context.MODE_PRIVATE).edit().clear().commit()
        TransferSnapshot.file(context).delete()
    }

    @After
    fun tearDown() {
        TransferSnapshot.file(context).delete()
    }

    @Test
    fun `the snapshot holds only exportable settings - no folder, pairing or transport state`() {
        val prefs = AppPreferences(context)
        prefs.setRetentionLocalDays(30)
        prefs.setRecordingFolderUri(android.net.Uri.parse("content://x/tree/y"))

        assertTrue(TransferSnapshot.write(context))

        val keys = JSONObject(TransferSnapshot.file(context).readText()).getJSONObject("settings").keys().asSequence().toSet()
        assertTrue(keys.isNotEmpty())
        assertTrue("only allow-listed keys", AppPreferences.EXPORTABLE_KEYS.containsAll(keys))
        assertFalse(keys.any { it.contains("folder") || it.contains("adb") || it.contains("pair") })
    }

    @Test
    fun `a phone with a snapshot and no settings of its own is offered the old ones, once`() {
        AppPreferences(context).setRetentionTimeHour(4)
        TransferSnapshot.write(context)
        context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit() // the new phone

        TransferSnapshot.noteFirstLaunch(context)

        assertTrue(TransferSnapshot.isOfferPending(context))
    }

    @Test
    fun `a phone that already has its own settings is not offered anything`() {
        AppPreferences(context).setRetentionTimeHour(4)
        TransferSnapshot.write(context)

        TransferSnapshot.noteFirstLaunch(context)

        assertFalse(TransferSnapshot.isOfferPending(context))
    }

    @Test
    fun `while an offer is open the snapshot is not overwritten by the new phone's empty settings`() {
        AppPreferences(context).setRetentionTimeHour(4)
        TransferSnapshot.write(context)
        val before = TransferSnapshot.file(context).readText()
        context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        TransferSnapshot.noteFirstLaunch(context)

        assertFalse(TransferSnapshot.write(context))

        assertEquals(before, TransferSnapshot.file(context).readText())
    }

    @Test
    fun `using the snapshot applies the settings but never the ones that delete recordings`() {
        val old = AppPreferences(context)
        old.setRetentionTimeHour(4)
        old.setRetentionLocalDays(30)
        old.setStorageCapBytes(1L shl 30)
        old.setRetentionTimeMinute(15)
        TransferSnapshot.write(context)
        context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        TransferSnapshot.noteFirstLaunch(context)

        val applied = TransferSnapshot.use(context)

        assertTrue(applied > 0)
        val now = AppPreferences(context)
        assertEquals(4, now.getRetentionTimeHour())
        assertEquals(15, now.getRetentionTimeMinute())
        assertEquals("a clean-up is never armed by a card", 0, now.getRetentionLocalDays())
        assertEquals(0L, now.getStorageCapBytes())
        assertTrue("the deleting settings wait in stage 2, asked about, not dropped", TransferSnapshot.isOfferPending(context))
    }

    @Test
    fun `saying no closes the offer and changes no setting`() {
        AppPreferences(context).setRetentionTimeHour(4)
        TransferSnapshot.write(context)
        context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        TransferSnapshot.noteFirstLaunch(context)

        TransferSnapshot.dismiss(context)

        assertFalse(TransferSnapshot.isOfferPending(context))
        assertEquals(AppPreferences(context).getRetentionTimeHour(), AppPreferences(context).getRetentionTimeHour())
        assertFalse("nothing was applied", context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE).all.keys.any { it in AppPreferences.EXPORTABLE_KEYS })
    }
}
