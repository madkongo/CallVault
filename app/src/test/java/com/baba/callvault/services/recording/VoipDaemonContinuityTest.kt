/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileDescriptor

/** C32: a recorder that died during an app call is said so, not blamed on the calling app. */
class VoipDaemonContinuityTest {

    private class FakeBinder : IBinder {
        val recipients = mutableListOf<IBinder.DeathRecipient>()
        var alive = true
        /** A failure to throw from linkToDeath instead of the platform stub RemoteException (which keeps no message). */
        var failWith: Exception? = null
        fun die() { alive = false; recipients.toList().forEach { it.binderDied() } }
        override fun getInterfaceDescriptor(): String? = null
        override fun pingBinder(): Boolean = alive
        override fun isBinderAlive(): Boolean = alive
        override fun queryLocalInterface(descriptor: String): IInterface? = null
        override fun dump(fd: FileDescriptor, args: Array<out String>?) = Unit
        override fun dumpAsync(fd: FileDescriptor, args: Array<out String>?) = Unit
        override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = false
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            if (!alive) throw (failWith ?: android.os.RemoteException("dead"))
            recipients += recipient
        }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            if (!recipients.remove(recipient)) throw NoSuchElementException("not linked")
            return true
        }
    }

    private var clockMs = 1_000L
    private fun watch(b: FakeBinder) = VoipDaemonContinuity.StartBinderWatch(b, startedAtMs = clockMs, now = { clockMs })

    // The watch: noted when it happens, on the binder the call started on.

    @Test
    fun `death of the start binder mid-call is noted with its time`() {
        val start = FakeBinder()
        val w = watch(start)
        clockMs = 28_500L
        start.die()
        assertEquals(28_500L, w.diedAtMs())
    }

    @Test
    fun `a healthy start binder is never noted as dead`() {
        val w = watch(FakeBinder())
        clockMs = 60_000L
        assertNull(w.diedAtMs())
    }

    @Test
    fun `death of an unrelated or newer binder is ignored`() {
        val start = FakeBinder()
        val relaunched = FakeBinder()
        val w = watch(start)
        clockMs = 5_000L
        relaunched.die()
        assertNull(w.diedAtMs())
        assertFalse(w.isFor(relaunched))
        assertTrue(w.isFor(start))
    }

    @Test
    fun `a death reported twice is counted once, at the first report`() {
        val start = FakeBinder()
        val w = watch(start)
        clockMs = 10_000L
        start.die()
        clockMs = 12_000L
        start.recipients.add(start.recipients.first()) // the same death delivered again
        start.recipients.toList().forEach { it.binderDied() }
        assertEquals(10_000L, w.diedAtMs())
    }

    @Test
    fun `a closed watch notes nothing after the call is over`() {
        val start = FakeBinder()
        val w = watch(start)
        w.close()
        clockMs = 99_000L
        start.die()
        assertNull(w.diedAtMs())
    }

    // The verdict at the end.

    private fun verdict(
        died: Long?, ended: Long, wall: Long = 110_165L, hostCurrent: Boolean = true, far: () -> Boolean? = { false },
        encoded: Long? = null, onEncodedRead: () -> Unit = {},
    ) = VoipDaemonContinuity.atEnd(
        died, startedAtMs = 1_000L, endSeenAtMs = ended, wallRecordedMs = wall, startHostIsCurrent = hostCurrent, readFarHeard = far,
        readEncodedMs = { onEncodedRead(); encoded },
    )

    private val grace = VoipDaemonContinuity.END_GRACE_MS

    @Test
    fun `a death before the call ended is a died recording, not asked of the new recorder`() {
        var asked = false
        val v = verdict(died = 28_500L, ended = 111_000L, far = { asked = true; false }, encoded = 27_000L)
        assertTrue(v.daemonDied)
        assertTrue("no one-sided blame after a death", v.farHeard)
        assertFalse("the new recorder is not asked", asked)
    }

    @Test
    fun `a death after the call ended does not count and the relaunched host is never asked`() {
        var asked = false
        val v = verdict(died = 111_500L, ended = 111_000L, far = { asked = true; false })
        assertFalse(v.daemonDied)
        assertEquals(110_165L, v.recordedMs)
        assertTrue("no one-sided blame from a relaunched host", v.farHeard)
        assertFalse(asked)
    }

    @Test
    fun `a death inside the grace window before the end falls back to the healthy label`() {
        val v = verdict(died = 111_000L - grace + 1, ended = 111_000L, encoded = 110_000L)
        assertFalse(v.daemonDied)
        assertEquals(110_165L, v.recordedMs)
        assertTrue(v.farHeard)
    }

    @Test
    fun `a death just outside the grace window counts as a died recording`() {
        val v = verdict(died = 111_000L - grace - 1, ended = 111_000L, encoded = 100_000L)
        assertTrue(v.daemonDied)
    }

    // Audit #6 (C32 grace): the file's own length decides "stopped early"; the death time only supports it.

    @Test
    fun `a death inside the grace window is the kill at hang-up and never stopped early, whatever the file says`() {
        val v = verdict(died = 111_000L - grace + 1, ended = 111_000L, encoded = 108_000L)
        assertFalse(v.daemonDied)
        assertEquals(110_165L, v.recordedMs)
    }

    @Test
    fun `the wall clock taken after the end debounce does not make a complete file look short`() {
        // endSeen - start = 110_000, the wall clock ran 2.5 s on (end debounce + stop): the file is 109_800 long.
        val v = verdict(died = 28_500L, ended = 111_000L, wall = 112_500L, encoded = 109_800L)
        assertFalse("a complete file is never stopped early", v.daemonDied)
    }

    @Test
    fun `a paused call is judged against its audio time, not the elapsed time`() {
        val short = verdict(died = 28_500L, ended = 111_000L, wall = 60_000L, encoded = 40_000L)
        assertTrue(short.daemonDied)
        val whole = verdict(died = 28_500L, ended = 111_000L, wall = 60_000L, encoded = 59_000L)
        assertFalse(whole.daemonDied)
    }

    @Test
    fun `a death inside the grace window with a complete file stays healthy`() {
        val v = verdict(died = 111_000L - grace + 1, ended = 111_000L, encoded = 110_000L)
        assertFalse(v.daemonDied)
        assertEquals(110_165L, v.recordedMs)
    }

    @Test
    fun `a death well before the end but a complete file is not stopped early`() {
        val v = verdict(died = 28_500L, ended = 111_000L, encoded = 109_900L)
        assertFalse("a complete file is never stopped early", v.daemonDied)
        assertTrue(v.farHeard)
    }

    @Test
    fun `a death before the end with a short file is died and reports the file length`() {
        val v = verdict(died = 28_500L, ended = 111_000L, encoded = 27_000L)
        assertTrue(v.daemonDied)
        assertEquals(27_000L, v.recordedMs)
    }

    @Test
    fun `an unreadable or zero file length falls back to the grace rule`() {
        for (enc in listOf(null, 0L)) {
            assertTrue("a death well before the end warns", verdict(died = 28_500L, ended = 111_000L, encoded = enc).daemonDied)
            assertFalse("a death in the grace window does not", verdict(died = 111_000L - grace + 1, ended = 111_000L, encoded = enc).daemonDied)
        }
    }

    @Test
    fun `the file is only measured when a death was noted, a healthy call costs nothing`() {
        var read = false
        verdict(died = null, ended = 111_000L, onEncodedRead = { read = true }, encoded = 5_000L)
        assertFalse(read)
        val v = verdict(died = null, ended = 111_000L, encoded = 5_000L)
        assertFalse(v.daemonDied)
    }

    @Test
    fun `the grace window is a couple of seconds, no more`() {
        assertTrue(grace in 1_500L..3_000L)
    }

    @Test
    fun `no watch or a host that is not the start host is not asked about the far side`() {
        var asked = false
        val v = verdict(died = null, ended = 111_000L, hostCurrent = false, far = { asked = true; false })
        assertFalse(v.daemonDied)
        assertTrue("no blame without proof the same host ran the call", v.farHeard)
        assertFalse(asked)
    }

    @Test
    fun `hostIsStartHost needs a watch, no death noted, and the same binder now`() {
        val start = FakeBinder()
        val w = watch(start)
        assertTrue(VoipDaemonContinuity.hostIsStartHost(w, start))
        assertFalse("no watch", VoipDaemonContinuity.hostIsStartHost(null, start))
        assertFalse("another binder now", VoipDaemonContinuity.hostIsStartHost(w, FakeBinder()))
        assertFalse("no recorder now", VoipDaemonContinuity.hostIsStartHost(w, null))
        start.die()
        assertFalse("death noted", VoipDaemonContinuity.hostIsStartHost(w, start))
    }

    @Test
    fun `linking to an already dead binder is reported, not silent`() {
        val dead = FakeBinder().also { it.alive = false }
        val w = watch(dead)
        assertFalse(w.linked)
        assertTrue(w.linkFailure.toString(), w.linkFailure?.isNotBlank() == true)
        assertNull(w.diedAtMs())
    }

    /** BabApps #484 F0c (design §11 leak 2): the link failure reaches CallEndLog, so it is the class and place, never the message. */
    @Test
    fun `a link failure never carries the exception message`() {
        val dead = FakeBinder().also { it.alive = false; it.failWith = IllegalStateException("binder of Dana Cohen 0501234567 is dead") }
        val failure = watch(dead).linkFailure!!
        listOf("Dana", "Cohen", "0501234567", "binder of").forEach { assertFalse("$failure leaks $it", failure.contains(it)) }
        assertTrue(failure, failure.startsWith("IllegalStateException"))
    }

    @Test
    fun `a linked watch says so`() {
        val w = watch(FakeBinder())
        assertTrue(w.linked)
        assertNull(w.linkFailure)
    }

    @Test
    fun `closing twice is harmless`() {
        val start = FakeBinder()
        val w = watch(start)
        w.close()
        w.close()
        assertTrue(start.recipients.isEmpty())
    }

    // The earliest sign of an ending.

    @Test
    fun `the end stamp keeps the first mark, not a later one`() {
        var t = 5_000L
        val stamp = VoipDaemonContinuity.EndSeenStamp { t }
        stamp.mark()
        t = 9_000L
        stamp.mark()
        assertEquals(5_000L, stamp.value())
    }

    @Test
    fun `the end stamp is cleared when the call goes on`() {
        var t = 5_000L
        val stamp = VoipDaemonContinuity.EndSeenStamp { t }
        stamp.mark()
        stamp.clear()
        assertNull(stamp.value())
        t = 7_000L
        stamp.mark()
        assertEquals(7_000L, stamp.value())
    }

    @Test
    fun `a healthy call keeps the recorder's own far answer and the wall length`() {
        val v = verdict(died = null, ended = 111_000L, far = { false })
        assertFalse(v.daemonDied)
        assertFalse("a really one-sided healthy call is still one-sided", v.farHeard)
        assertEquals(110_165L, v.recordedMs)
    }

    @Test
    fun `an unreadable far answer on a healthy call never cries wolf`() {
        assertTrue(verdict(died = null, ended = 111_000L, far = { null }).farHeard)
    }

    @Test
    fun `after a death the length is the file's own, with the death offset as supporting evidence`() {
        val v = verdict(died = 28_500L, ended = 111_000L, encoded = 27_000L)
        assertEquals(27_000L, v.recordedMs)
        assertEquals(27_500L, v.diedAfterStartMs)
    }

    @Test
    fun `the always-on line names the death, both lengths and the bytes`() {
        val line = VoipDaemonContinuity.deathLine(27_500L, 110_165L, 412_000L)
        assertTrue(line, line.contains("recorder died during the app call"))
        assertTrue(line, line.contains("27500 ms after the start"))
        assertTrue(line, line.contains("recorded(wall)=110165 ms"))
        assertTrue(line, line.contains("file=412000 bytes"))
        assertFalse(line, line.contains("blocks capture"))
    }

    @Test
    fun `take hands the stamp to the ending call and leaves nothing for the next`() {
        var t = 5_000L
        val stamp = VoipDaemonContinuity.EndSeenStamp { t }
        stamp.mark()
        assertEquals(5_000L, stamp.take())
        assertNull("nothing left behind", stamp.value())
    }

    @Test
    fun `a call aborted after its end was seen does not leak that stamp into the next call, whose death counts`() {
        var t = 100_000L
        val stamp = VoipDaemonContinuity.EndSeenStamp { t }
        stamp.mark()                       // END on IN_COMMUNICATION -> IN_CALL
        val abortStamp = stamp.take()      // the abort ends the call with its own stamp
        assertEquals(100_000L, abortStamp)
        t = 400_000L
        stamp.clear()                      // the next call starts: per call
        t = 500_000L
        stamp.mark()                       // its real end
        val endSeen = stamp.take()!!
        // a recorder death 30 s into that call, 70 s before its end, is a died recording
        val v = VoipDaemonContinuity.atEnd(
            diedAtMs = 430_000L, startedAtMs = 400_000L, endSeenAtMs = endSeen, wallRecordedMs = 100_000L,
            startHostIsCurrent = false, readFarHeard = { false }, readEncodedMs = { 20_000L },
        )
        assertTrue(v.daemonDied)
    }

    @Test
    fun `voice audio coming back clears the first mark so the later real end uses the later stamp`() {
        var t = 10_000L
        val stamp = VoipDaemonContinuity.EndSeenStamp { t }
        stamp.mark()
        stamp.clear()                      // voice came back inside the debounce
        t = 90_000L
        stamp.mark()                       // the real end
        assertEquals(90_000L, stamp.take())
    }

    // Carrier path liveness.

    @Test
    fun `a binder swapped for a new one is a lost recorder even though the new one answers`() {
        val start = FakeBinder()
        val fresh = FakeBinder()
        assertTrue(VoipDaemonContinuity.recorderLost(start, fresh, pingAlive = true))
    }

    @Test
    fun `the same binder alive is not lost, and the same binder not answering is`() {
        val start = FakeBinder()
        assertFalse(VoipDaemonContinuity.recorderLost(start, start, pingAlive = true))
        assertTrue(VoipDaemonContinuity.recorderLost(start, start, pingAlive = false))
    }

    @Test
    fun `no recorder held now is lost, and no remembered start never invents a swap`() {
        assertTrue(VoipDaemonContinuity.recorderLost(FakeBinder(), null, pingAlive = false))
        assertFalse(VoipDaemonContinuity.recorderLost(null, FakeBinder(), pingAlive = true))
    }

    @Test
    fun `the far side counts as measured only when the start host itself answered`() {
        assertTrue(verdict(died = null, ended = 111_000L, far = { true }).farMeasured)
        assertTrue(verdict(died = null, ended = 111_000L, far = { false }).farMeasured)
        assertFalse("no answer", verdict(died = null, ended = 111_000L, far = { null }).farMeasured)
        assertFalse("another host", verdict(died = null, ended = 111_000L, hostCurrent = false, far = { true }).farMeasured)
        assertFalse("a death", verdict(died = 28_500L, ended = 111_000L, far = { true }, encoded = 20_000L).farMeasured)
    }
}
