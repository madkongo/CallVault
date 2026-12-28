/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.OwnPublishLedger
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #157: a row with the CONFIRMED origin (the user's own, from a later build) is OWN for uploads and the Drive-only move too,
 * whatever its name. Without it the file's Drive upload would stop (its name does not fit the template, so it read FOREIGN).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FileOwnershipConfirmedTest {
    @get:Rule val dbRule = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val oddName = "voice memo 7.m4a"
    private val template = "{date}_{direction}_{number}"

    @Test
    fun `classOf reads a CONFIRMED row as own even when its name fits no template`() {
        val ownership = FileOwnership.of(mapOf(oddName to RecordingOrigin.CONFIRMED), emptySet(), template)

        assertEquals(Ownership.OWN, ownership.classOf(oddName))
    }

    @Test
    fun `classOf still reads FOUND and DRIVE_SEEN rows with an odd name as foreign`() {
        val ownership = FileOwnership.of(mapOf(oddName to RecordingOrigin.FOUND, "x.m4a" to RecordingOrigin.DRIVE_SEEN), emptySet(), template)

        assertEquals(Ownership.FOREIGN, ownership.classOf(oddName))
        assertEquals(Ownership.FOREIGN, ownership.classOf("x.m4a"))
    }

    @Test
    fun `classOfOne reads a CONFIRMED row as own even when its name fits no template`(): Unit = runBlocking {
        OwnPublishLedger.file(context).delete()
        RecordingCatalog.recordLocal(context, oddName, "content://dev/document/x".toUri(), 10L, 1L, RecordingOrigin.CONFIRMED)

        assertEquals(Ownership.OWN, FileOwnership.classOfOne(context, oddName))
    }
}
