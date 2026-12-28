/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.server.IRecorderService
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** BabApps #579 round 3, §4: the dump fallback is bounded under its own name, and what it said (or did not) is told apart. */
class VoipOwnersReaderDumpTest {

    private val calls = AtomicInteger(0)
    private val hang = CountDownLatch(1)

    @Before fun setUp() { BoundedCall.forgetForTest(); VoipOwnersReader.dumpCapMs = 80L }

    @After fun tearDown() { hang.countDown(); BoundedCall.forgetForTest(); VoipOwnersReader.dumpCapMs = VoipOwnersReader.DUMP_CAP_MS }

    private val dumpText = "  AudioPlaybackConfiguration piid:1 type:x u/pid:10321/1 state:started attr:AudioAttributes: usage=USAGE_VOICE_COMMUNICATION content=CONTENT_TYPE_SPEECH\n"

    private fun service(dump: () -> String?): IRecorderService = mockk<IRecorderService>(relaxed = true).also {
        every { it.diagnosticDump("voip_owners", any()) } answers { calls.incrementAndGet(); dump() }
    }

    private fun readDump(s: IRecorderService) = VoipOwnersReader.read(s, skipLive = true)

    @Test
    fun `a dump that answers is read, and says so`() {
        val r = readDump(service { dumpText })
        assertEquals(VoipOwnersReader.DumpOutcome.ANSWERED, r.dump)
        assertNotNull(r.owners)
        assertEquals(1, r.owners!!.players.size)
        assertFalse(r.binderThrew)
    }

    @Test
    fun `a dump the host gave up on (null) is no answer, not an empty one`() {
        val r = readDump(service { null })
        assertEquals(VoipOwnersReader.DumpOutcome.NO_ANSWER, r.dump)
        assertNull(r.owners)
        assertFalse(r.binderThrew)
    }

    @Test
    fun `a binder that throws ran no dump`() {
        val r = readDump(service { throw IllegalStateException("binder dead") })
        assertEquals(VoipOwnersReader.DumpOutcome.THREW, r.dump)
        assertNull(r.owners)
        assertTrue(r.binderThrew)
    }

    @Test
    fun `a hung binder is one dump ever, the call that passed the cap times out, every later one finds the slot taken`() {
        val s = service {
            while (hang.count > 0) try { hang.await() } catch (_: InterruptedException) { /* a binder call is not interruptible */ }
            null
        }
        val first = readDump(s)
        assertEquals(VoipOwnersReader.DumpOutcome.TIMED_OUT, first.dump)
        assertNull(first.owners)
        repeat(5) {
            val later = readDump(s)
            assertEquals(VoipOwnersReader.DumpOutcome.BUSY, later.dump)
            assertNull(later.owners)
        }
        assertEquals("one dump was ever started", 1, calls.get())
        hang.countDown()
        Thread.sleep(150)
        assertEquals("the slot is free again once the host answers", VoipOwnersReader.DumpOutcome.NO_ANSWER, readDump(service { null }).dump)
    }

    private fun hangingService(): IRecorderService = service {
        while (hang.count > 0) try { hang.await() } catch (_: InterruptedException) { /* a binder call is not interruptible */ }
        null
    }

    @Test
    fun `I9 a rebound binder gets a fresh dump slot while the old one still hangs, and no more than two threads are ever stuck`() {
        val first = hangingService()
        assertEquals(VoipOwnersReader.DumpOutcome.TIMED_OUT, readDump(first).dump)
        assertEquals("the hung binder finds its own slot taken", VoipOwnersReader.DumpOutcome.BUSY, readDump(first).dump)
        val second = hangingService()
        assertEquals("a new binder is asked: its slot is its own", VoipOwnersReader.DumpOutcome.TIMED_OUT, readDump(second).dump)
        assertEquals(2, calls.get())
        val third = service { dumpText }
        assertEquals("two are stuck: a third binder is not given a thread", VoipOwnersReader.DumpOutcome.BUSY, readDump(third).dump)
        assertEquals("no third dump was started", 2, calls.get())
        hang.countDown()
        Thread.sleep(150)
        assertEquals(VoipOwnersReader.DumpOutcome.ANSWERED, readDump(third).dump)
    }

    @Test
    fun `a dump held back by its floor runs nothing and says DEFERRED`() {
        val s = service { dumpText }
        val r = VoipOwnersReader.read(s, skipLive = true, dumpAllowed = false)
        assertEquals(VoipOwnersReader.DumpOutcome.DEFERRED, r.dump)
        assertNull(r.owners)
        assertEquals(0, calls.get())
    }
}
