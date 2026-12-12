/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.callwatch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.media.journal.AacJournal
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Fix round 2 N2: a spare's journal starts with the app's preamble and is append-only, so the recorder's records never overwrite it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallWatchSparesJournalTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val dir = CallWatchSpares.dir(ctx)

    @Before fun clean() { dir.deleteRecursively() }

    private fun journals() = dir.listFiles()!!.filter { it.name.endsWith(".journal") }

    @Test fun `every armed spare's journal holds the preamble, and the recorder's writes follow it`() {
        val fds = CallWatchSpares.open(ctx)
        try {
            assertEquals(CallWatchSpares.COUNT, journals().size)
            journals().forEach { assertArrayEquals("CVJ1".toByteArray(), it.readBytes().copyOf(4)); assertEquals(AacJournal.PREAMBLE_BYTES.toLong(), it.length()) }
            // The recorder writes through the journal fd (index 1 of each spare's three): it lands after the preamble.
            java.io.FileOutputStream(fds[1].fileDescriptor).write(byteArrayOf(9, 9, 9))
            val written = journals().single { it.length() > AacJournal.PREAMBLE_BYTES }
            assertEquals(AacJournal.PREAMBLE_BYTES + 3L, written.length())
            assertArrayEquals("CVJ1".toByteArray(), written.readBytes().copyOf(4))
        } finally {
            fds.forEach { runCatching { it.close() } }
        }
    }

    @Test fun `a journal that already holds records is never rewritten at a re-arm`() {
        CallWatchSpares.open(ctx).forEach { it.close() }
        val j = journals().first()
        j.appendBytes(byteArrayOf(1, 2, 3, 4))
        val before = j.readBytes()
        CallWatchSpares.writePreamble(j)
        assertArrayEquals(before, j.readBytes())
    }
}
