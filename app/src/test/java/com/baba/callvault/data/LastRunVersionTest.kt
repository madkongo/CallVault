/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G17-C (§14.1): the "newer data" card names the newest build that ever opened the data; an older build never lowers it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LastRunVersionTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `only a higher version code replaces the stored name`() {
        assertNull(LastRunVersion.name(context))
        LastRunVersion.recordIfNewer(context, 20800, "2.5.3")
        LastRunVersion.recordIfNewer(context, 20722, "2.5.2")
        assertEquals("2.5.3", LastRunVersion.name(context))
        LastRunVersion.recordIfNewer(context, 20900, "2.6.0")
        assertEquals("2.6.0", LastRunVersion.name(context))
    }
}
