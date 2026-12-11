/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.ChannelMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #432, round 4: which capture channel is YOUR side comes from the learned channel map, never from a guess. Unknown is null,
 * and null means the wording says only that one side is gone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NearChannelTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        ChannelMapCache.forgetForTest(context)
    }

    @Test
    fun `the near channel is the one that is not the far party, and unknown is null`() {
        assertEquals(1, NearChannel.of(ChannelMap.A_IS_FAR))
        assertEquals(0, NearChannel.of(ChannelMap.B_IS_FAR))
        assertNull(NearChannel.of(ChannelMap.UNKNOWN))
    }

    @Test
    fun `nothing learned yet reads as unknown, and what the last call learned is read back`() {
        assertEquals(ChannelMap.UNKNOWN, ChannelMapCache.read(context))
        ChannelMapCache.write(context, ChannelMap.B_IS_FAR)
        assertEquals(ChannelMap.B_IS_FAR, ChannelMapCache.read(context))
    }

    @Test
    fun `a later call that no longer trusts the map overwrites it with unknown, so a stale map is not kept`() {
        ChannelMapCache.write(context, ChannelMap.A_IS_FAR)
        ChannelMapCache.write(context, ChannelMap.UNKNOWN)
        assertEquals(ChannelMap.UNKNOWN, ChannelMapCache.read(context))
    }

    @Test
    fun `the user's own override beats the cache`() {
        ChannelMapCache.write(context, ChannelMap.A_IS_FAR)
        assertEquals(ChannelMap.B_IS_FAR, ChannelMapCache.resolve(context, overrideKey = ChannelMap.B_IS_FAR.key))
        assertEquals(ChannelMap.A_IS_FAR, ChannelMapCache.resolve(context, overrideKey = null))
    }

    @Test
    fun `the source of the near channel is named, override or learned or unknown`() {
        assertEquals(0 to "override", NearChannel.resolve(context, overrideKey = ChannelMap.B_IS_FAR.key))
        ChannelMapCache.write(context, ChannelMap.A_IS_FAR)
        assertEquals(1 to "learned", NearChannel.resolve(context, overrideKey = null))
        ChannelMapCache.write(context, ChannelMap.UNKNOWN)
        assertEquals(null to "unknown", NearChannel.resolve(context, overrideKey = null))
    }
}
