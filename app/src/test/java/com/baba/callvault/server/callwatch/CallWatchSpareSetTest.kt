/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server.callwatch

import android.os.ParcelFileDescriptor
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** rv-callwatch-build-gp H6 / sf HIGH: the recorder keeps an ENDED spare until the app confirms it adopted it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallWatchSpareSetTest {
    @get:Rule val tmp = TemporaryFolder()
    private val set = CallWatchSpareSet(CallWatchLog({ 0L }))

    private fun spare(id: String): Array<ParcelFileDescriptor> {
        File(tmp.root, "$id.facts").writeText("v=1;id=$id\n")
        return listOf("audio", "journal", "facts").map {
            ParcelFileDescriptor.open(File(tmp.root, "$id.$it"), ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE)
        }.toTypedArray()
    }

    private fun ended(id: String) {
        set.replaceUnused(spare(id))
        set.markLive(set.take(id)!!)
        set.markEnded(id)
    }

    @Test fun `H6 - adoption hands the fds but the recorder keeps the spare until the app confirms`() {
        ended("a1")
        assertFalse(set.adopt("a1", live = null, discarded = false).containsKey(CallWatchWire.KEY_REFUSED))
        assertTrue(set.listWire().contains("a1:ENDED"))
        // The app died before it confirmed: the next run gets the same spare again.
        assertFalse(set.adopt("a1", live = null, discarded = false).containsKey(CallWatchWire.KEY_REFUSED))
        assertTrue(set.release("a1"))
        assertFalse(set.listWire().contains("a1"))
    }

    @Test fun `H6 - only an ENDED spare that was handed out can be released`() {
        set.replaceUnused(spare("b2"))
        assertFalse(set.release("b2"))
        assertTrue(set.listWire().contains("b2:ARMED"))
        ended("c3")
        assertFalse(set.release("c3"))
        assertTrue(set.listWire().contains("c3:ENDED"))
    }
}
