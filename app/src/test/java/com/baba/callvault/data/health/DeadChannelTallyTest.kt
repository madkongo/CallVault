/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #432: a channel that is dead on EVERY call of a phone is structural (a route that never carries that side), not a lost
 * side of one call. The verdict still warns; the always-on log says when it repeats so a report can tell the two apart.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeadChannelTallyTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        context.getSharedPreferences("cv_dead_channel", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `the first dead channel is only counted, the same channel again says it repeats`() {
        val tally = DeadChannelTally(context)
        assertNull(tally.noteLine(deadChannel = 0))
        val line = tally.noteLine(deadChannel = 0)!!.render()
        assertTrue(line, "channel 0" in line && "2 of the last 2" in line)
    }

    @Test
    fun `a healthy call in between is counted, and a different channel is not the same side`() {
        val tally = DeadChannelTally(context)
        tally.noteLine(0); tally.noteLine(null)
        val line = tally.noteLine(0)!!.render()
        assertTrue(line, "2 of the last 3" in line)
        assertNull(DeadChannelTally(context).noteLine(1))
    }

    @Test
    fun `it keeps only the last ten calls, across a restart of the process`() {
        repeat(25) { DeadChannelTally(context).noteLine(null) }
        assertNull(DeadChannelTally(context).noteLine(0))
        assertEquals(10, DeadChannelTally(context).historySize())
    }
}
