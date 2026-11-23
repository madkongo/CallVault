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
        fun die() { alive = false; recipients.toList().forEach { it.binderDied() } }
        override fun getInterfaceDescriptor(): String? = null
        override fun pingBinder(): Boolean = alive
        override fun isBinderAlive(): Boolean = alive
        override fun queryLocalInterface(descriptor: String): IInterface? = null
        override fun dump(fd: FileDescriptor, args: Array<out String>?) = Unit
        override fun dumpAsync(fd: FileDescriptor, args: Array<out String>?) = Unit
        override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = false
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) { recipients += recipient }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = recipients.remove(recipient)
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

    private fun verdict(died: Long?, ended: Long, wall: Long = 110_165L, far: () -> Boolean? = { false }) =
        VoipDaemonContinuity.atEnd(died, startedAtMs = 1_000L, callEndedAtMs = ended, wallRecordedMs = wall, readFarHeard = far)

    @Test
    fun `a death before the call ended is a died recording, not asked of the new recorder`() {
        var asked = false
        val v = verdict(died = 28_500L, ended = 111_000L, far = { asked = true; false })
        assertTrue(v.daemonDied)
        assertTrue("no one-sided blame after a death", v.farHeard)
        assertFalse("the new recorder is not asked", asked)
    }

    @Test
    fun `a death after the call ended does not count`() {
        val v = verdict(died = 111_500L, ended = 111_000L, far = { true })
        assertFalse(v.daemonDied)
        assertEquals(110_165L, v.recordedMs)
        assertTrue(v.farHeard)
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
    fun `after a death the length is capped by when the recorder died, not the wall clock`() {
        val v = verdict(died = 28_500L, ended = 111_000L)
        assertEquals(27_500L, v.recordedMs)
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
}
