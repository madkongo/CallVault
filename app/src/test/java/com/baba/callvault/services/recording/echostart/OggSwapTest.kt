/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.echostart

import com.baba.callvault.services.recording.echostart.FrameSwapRules.Refusal
import com.baba.callvault.services.recording.echostart.OggPages.Page
import com.baba.callvault.services.recording.echostart.OggSwap.Doubt
import com.baba.callvault.system.storage.repair.OggRepair
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** BabApps #698, design §6 tests 24 to 26: an Opus recording's first pages swapped, and every other byte left as it was. */
class OggSwapTest {

    @get:Rule val folder = TemporaryFolder()

    /** Of every length that matters to a page's segment table: short, just under, at and over 255, and twice that. */
    private val sizes = listOf(3, 254, 255, 256, 510, 60)
    private fun packets(count: Int, seed: Int) = List(count) { i -> ByteArray(sizes[(i + seed) % sizes.size]) { (it * 7 + i * 31 + seed).toByte() } }

    private val recorded = packets(12, seed = 1)
    private val corrected = packets(7, seed = 2)
    private val original = OggPages.recording(recorded, serial = 77, firstGranule = 960)
    private val opening = OggPages.recording(corrected, serial = 88, firstGranule = 960)

    private fun file(pages: List<Page>): File = file(OggPages.bytes(pages))
    private fun file(bytes: ByteArray): File = folder.newFile().apply { writeBytes(bytes) }
    private val fixed: File by lazy { folder.newFile() }

    private fun write(from: File, new: File, frames: Int = 7, swap: Int = 5, goOn: () -> Unit = {}): Doubt? = OggSwap.write(from, new, frames, swap, fixed, goOn)
    private fun write(from: List<Page> = original, new: List<Page> = opening, frames: Int = 7, swap: Int = 5): Doubt? = write(file(from), file(new), frames, swap)

    private fun List<Page>.change(index: Int, how: (Page) -> Page) = mapIndexed { i, page -> if (i == index) how(page) else page }

    /** The file as it should be: the recording's own pages, with the opening's packets in the first [swap] that hold sound. */
    private fun expected(from: List<Page>, swap: Int, headers: Int = 2) =
        from.mapIndexed { i, page -> if (i in headers until headers + swap) page.copy(body = corrected[i - headers], segments = opening[i - headers + 2].segments) else page }

    @Test fun `test 24 the swapped pages hold the opening's packets under the recording's own page heads`() {
        assertNull(write())
        assertArrayEquals(OggPages.bytes(expected(original, swap = 5)), fixed.readBytes())
    }

    @Test fun `test 24 outside the swapped pages the file is byte for byte the recording`() {
        val was = OggPages.bytes(original)
        assertNull(write(file(was), file(opening)))
        val now = fixed.readBytes()
        val headers = OggPages.bytes(original.take(2)).size
        val rest = OggPages.bytes(original.drop(7)).size
        assertArrayEquals(was.copyOf(headers), now.copyOf(headers))
        assertArrayEquals(was.copyOfRange(was.size - rest, was.size), now.copyOfRange(now.size - rest, now.size))
    }

    @Test fun `test 24 what follows the swap is copied as it is, a page that no reader knows too`() {
        val was = OggPages.bytes(original) + ByteArray(600_000) { (it / 3).toByte() }
        assertNull(write(file(was), file(opening)))
        val rest = was.size - OggPages.bytes(original.take(7)).size
        val now = fixed.readBytes()
        assertArrayEquals(was.copyOfRange(was.size - rest, was.size), now.copyOfRange(now.size - rest, now.size))
        assertNull(OggSwap.check(file(was), fixed, 5) {})
    }

    @Test fun `test 24 a tags packet over two pages is all header, so frame 0 is still frame 0`() {
        val tags = listOf("OpusTags".toByteArray() + ByteArray(502), ByteArray(40))
        val from = OggPages.recording(recorded, serial = 77, firstGranule = 960, tags = tags)
        assertNull(write(from))
        assertArrayEquals(OggPages.bytes(expected(from, swap = 5, headers = 3)), fixed.readBytes())
        assertNull(OggSwap.check(file(from), fixed, 5) {})
    }

    @Test fun `test 24 every frame may be swapped, and the last page still ends the stream`() {
        val from = original.take(9).change(8) { it.copy(flags = 4) }
        assertNull(write(from, swap = 7))
        assertArrayEquals(OggPages.bytes(expected(from, swap = 7)), fixed.readBytes())
        assertTrue("whole, and marked as ended", OggRepair.verify(fixed))
        assertNull(OggSwap.check(file(from), fixed, 7) {})
    }

    @Test fun `test 25 a file that does not begin with the two Opus headers is not known`() {
        val notHead = { page: Page -> page.copy(body = "OpusHeat".toByteArray() + ByteArray(11)) }
        val notTags = { page: Page -> page.copy(body = "OpusTagz".toByteArray() + ByteArray(15)) }
        for ((from, new) in listOf(original.change(0, notHead) to opening, original.change(1, notTags) to opening, original to opening.change(1, notTags))) {
            assertEquals(Doubt.HEADERS, write(from, new))
        }
    }

    @Test fun `test 25 sound on the page where the tags end is not known`() {
        val shared = original.change(1) { it.copy(body = OggPages.TAGS + recorded[0], segments = listOf(OggPages.TAGS.size) + original[2].segments) }
        assertEquals(Doubt.HEADERS, write(shared))
    }

    @Test fun `test 25 a wrong CRC is not known, in the opening, in the swap or right after it`() {
        fun broken(pages: List<Page>, index: Int) = OggPages.bytes(pages).also { it[OggPages.bytes(pages.take(index + 1)).size - 1]++ }
        assertEquals("in the swap", Doubt.PAGE, write(file(broken(original, 4)), file(opening)))
        assertEquals("the page after it", Doubt.PAGE, write(file(broken(original, 7)), file(opening)))
        assertEquals("in the opening, past the swap", Doubt.PAGE, write(file(original), file(broken(opening, 8))))
    }

    @Test fun `test 25 another serial, a gap in the numbers or an end in the middle is not known`() {
        for (change in listOf<(Page) -> Page>({ it.copy(serial = 5) }, { it.copy(sequence = it.sequence + 1) }, { it.copy(flags = 4) }, { it.copy(flags = 2) })) {
            assertEquals(Doubt.STREAM, write(original.change(3, change)))
            assertEquals(Doubt.STREAM, write(new = opening.change(3, change)))
        }
    }

    @Test fun `test 25 two packets in a page, half a packet or none is not known`() {
        val changes = listOf<(Page) -> Page>(
            { it.copy(body = ByteArray(30), segments = listOf(10, 20)) },
            { it.copy(body = ByteArray(510), segments = listOf(255, 255)) },
            { it.copy(body = ByteArray(265), segments = listOf(10, 255)) },
            { it.copy(body = ByteArray(0), segments = listOf(0)) },
            { it.copy(flags = 1) },
        )
        for ((i, change) in changes.withIndex()) {
            assertEquals("change $i", Doubt.PACKETS, write(original.change(3, change)))
            assertEquals("change $i", Doubt.PACKETS, write(new = opening.change(3, change)))
        }
    }

    @Test fun `test 25 pages that are not one frame apart are not known`() {
        val gap = original.mapIndexed { i, page -> if (i >= 4) page.copy(granule = page.granule + 960) else page }
        assertEquals(Doubt.TIMES, write(gap))
        assertEquals("a start before 0", Doubt.TIMES, write(OggPages.recording(recorded, serial = 77, firstGranule = -960)))
    }

    @Test fun `test 25 numbers of frames that do not fit are not known`() {
        assertEquals("fewer pages than frames were counted", Doubt.COUNT, write(frames = 8))
        assertEquals("more pages than frames were counted", Doubt.COUNT, write(frames = 6))
        assertEquals("a recording shorter than the swap", Doubt.COUNT, write(original.take(6)))
        assertEquals("a swap to the end by an opening that heard more", Doubt.COUNT, write(original.take(7)))
        assertEquals("a swap of all the opening, and the recording goes on", Doubt.COUNT, write(swap = 7))
    }

    @Test fun `test 26 what was written passes, and any other file does not`() {
        assertNull(write())
        val good = expected(original, swap = 5)
        fun verdict(pages: List<Page>): Refusal? = check(OggPages.bytes(pages))
        assertNull(verdict(good))
        assertEquals("the page of another moment", Refusal.PAGE, verdict(good.mapIndexed { i, page -> if (i < 2) page else page.copy(granule = page.granule + 960) }))
        assertEquals("other tags", Refusal.CODEC_DATA, verdict(good.change(1) { it.copy(body = OggPages.TAGS.copyOf().also { b -> b[12] = 9 }) }))
        assertEquals("a page more", Refusal.FRAME_COUNT, verdict(good + good.last().copy(sequence = 14, granule = good.last().granule + 960)))
        assertEquals("a page less", Refusal.FRAME_COUNT, verdict(good.dropLast(1)))
        assertEquals("another packet after the swap", Refusal.FRAME_BYTES, verdict(good.change(10) { it.copy(body = it.body.copyOf().also { b -> b[0]++ }) }))
    }

    @Test fun `test 26 a swapped page that was damaged on its way is refused`() {
        val good = expected(original, swap = 5)
        val at = OggPages.bytes(good.take(5)).size - 1
        assertEquals(Refusal.PAGE, check(OggPages.bytes(good).also { it[at]++ }))
    }

    private fun check(bytes: ByteArray): Refusal? = OggSwap.check(file(original), file(bytes), 5) {}

    private class Stop : Exception()

    @Test fun `test 26 a long rest is copied and compared in pieces, and either stops when told to`() {
        val long = OggPages.bytes(original) + ByteArray(1_000_000)
        val from = file(long)
        fun asked(work: (() -> Unit) -> Unit): Int { var n = 0; work { n++ }; return n }
        fun stopsAt(count: Int, work: (() -> Unit) -> Unit): Boolean {
            var n = 0
            return runCatching { work { if (++n == count) throw Stop() } }.exceptionOrNull() is Stop
        }
        val new = file(opening)
        // The headers, the first swapped page, and four pieces of 256 KB.
        assertEquals(6, asked { write(from, new, goOn = it) })
        assertEquals(6, asked { OggSwap.check(from, fixed, 5, it) })
        assertTrue(stopsAt(6) { write(from, new, goOn = it) })
        assertNull(write(from, new))
        assertTrue(stopsAt(6) { OggSwap.check(from, fixed, 5, it) })
    }

    @Test fun `the recording itself is only read`() {
        val from = file(original)
        assertNull(write(from, file(opening)))
        assertArrayEquals(OggPages.bytes(original), from.readBytes())
    }
}
