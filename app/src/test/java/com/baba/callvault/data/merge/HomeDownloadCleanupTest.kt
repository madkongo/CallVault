/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import com.baba.callvault.system.updates.UpdateCallGate
import io.mockk.every
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.FilterInputStream
import java.util.concurrent.atomic.AtomicBoolean

class HomeDownloadCleanupTest : HomeMergeFixture() {
    @Test fun missingProofAfterClose() = runBlocking<Unit> {
        val row = requireNotNull(dao.findByName(partB))
        dao.upsert(row.copy(localUri=null,localSizeBytes=null,driveUri=row.localUri,driveSizeBytes=50))
        val busy = AtomicBoolean()
        every { UpdateCallGate.callFree(any(),"creating recordings") } answers { !busy.get() }
        val old = MergeIO.stream
        try {
            MergeIO.stream = { c,u ->
                val input = old(c,u)
                if (u != p.uri("dev/$partB") || published.isEmpty()) input
                else object : FilterInputStream(requireNotNull(input)) {
                    override fun close() {
                        super.close()
                        busy.set(true)
                    }
                }
            }
            val offer = join()
            assertTrue(busy.getAndSet(false))
            MergeIO.stream = old
            assertNotNull(dao.findByName(published.single().name))
            assertEquals(MergeIssue.SELECTION,offer.display(context))
            assertFalse(home.moveCreatedSelection(offer))
            assertTrue(p.moves.isEmpty())
        } finally { MergeIO.stream = old }
    }

    private enum class Boundary { EXTRA_BYTE, BEFORE_EOF, AFTER_CLOSE }

    private fun endOfSource(boundary: Boundary) = runBlocking<Unit> {
        val offer = join()
        assertNull(offer.display(context))
        val old = MergeIO.stream
        val ring = AtomicBoolean()
        val readLast = AtomicBoolean()
        val eofAttempted = AtomicBoolean()
        every { UpdateCallGate.callFree(any(),"creating recordings") } answers { !ring.getAndSet(false) }
        try {
            MergeIO.stream = { c,u ->
                val input = old(c,u)
                if (u != p.uri("dev/$partB")) input
                else object : FilterInputStream(requireNotNull(input)) {
                    private var left = 50
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val n = super.read(b,off,len)
                        left -= n
                        if (left == 0) {
                            readLast.set(true)
                            ring.set(boundary == Boundary.BEFORE_EOF)
                        }
                        return n
                    }
                    override fun read(): Int {
                        // A later readiness check must not mask a missing pre-EOF check.
                        eofAttempted.set(true)
                        ring.set(false)
                        return if (boundary == Boundary.EXTRA_BYTE) 42 else super.read()
                    }
                    override fun close() {
                        super.close()
                        if (boundary == Boundary.AFTER_CLOSE) ring.set(true)
                    }
                }
            }
            assertFalse(home.moveCreatedSelection(offer))
            assertTrue(readLast.get())
            assertEquals(boundary != Boundary.BEFORE_EOF,eofAttempted.get())
            assertFalse(ring.get())
            assertTrue(p.moves.isEmpty())
        } finally { MergeIO.stream = old }
    }

    @Test fun trailingByte() = endOfSource(Boundary.EXTRA_BYTE)
    @Test fun callBeforeEof() = endOfSource(Boundary.BEFORE_EOF)
    @Test fun callAfterClose() = endOfSource(Boundary.AFTER_CLOSE)
}
