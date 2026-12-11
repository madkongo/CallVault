/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

/** G11-B r1 #4: one throw inside a listing build must not end Home's listing collector. */
class HomeListingSafetyNetTest {
    private val previous = HomeListing.LOADING.copy(basis = HomeListing.Basis.Loaded)

    @Test fun `a build that throws keeps the previous listing and logs only the class`() = runBlocking {
        val notes = mutableListOf<SafeLine>()

        val kept = HomeListing.buildKeeping(previous, notes::add) { throw IllegalStateException("Dana +972501234567") }

        assertSame(previous, kept)
        assertEquals(listOf(UiLines.HOME_LISTING_BUILD_FAILED), notes.map { it.template })
        assertEquals(false, notes.single().render().contains("Dana"))
        assertEquals(false, notes.single().render().contains("972"))
    }

    @Test fun `a build that works is returned and logs nothing`() = runBlocking {
        val notes = mutableListOf<SafeLine>()
        val built = previous.copy(basis = HomeListing.Basis.NotLoaded)

        assertSame(built, HomeListing.buildKeeping(previous, notes::add) { built })
        assertEquals(0, notes.size)
    }

    @Test fun `a cancelled build is still cancelled, never swallowed`() {
        try {
            runBlocking { HomeListing.buildKeeping(previous, {}) { throw CancellationException("newer input") } }
            fail("cancellation must pass through")
        } catch (expected: CancellationException) {
            assertEquals("newer input", expected.message)
        }
    }
}
