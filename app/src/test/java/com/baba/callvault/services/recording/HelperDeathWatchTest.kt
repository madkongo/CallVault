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
import com.baba.callvault.services.recording.verdict.CallFacts
import com.baba.callvault.services.recording.verdict.CallVerdict
import com.baba.callvault.services.recording.verdict.CapturePath
import com.baba.callvault.services.recording.verdict.Connection
import com.baba.callvault.services.recording.verdict.FinishState
import com.baba.callvault.services.recording.verdict.HelperDeath
import com.baba.callvault.utils.safelog.templates.CallEndLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileDescriptor

/** BabApps #685: from a report alone, whether the recorder helper died mid-call and whether resilient recording kept the call. */
class HelperDeathWatchTest {

    private class FakeBinder(var alive: Boolean = true) : IBinder {
        val recipients = mutableListOf<IBinder.DeathRecipient>()
        fun die() { alive = false; recipients.toList().forEach { it.binderDied() } }
        override fun getInterfaceDescriptor(): String? = null
        override fun pingBinder(): Boolean = alive
        override fun isBinderAlive(): Boolean = alive
        override fun queryLocalInterface(descriptor: String): IInterface? = null
        override fun dump(fd: FileDescriptor, args: Array<out String>?) = Unit
        override fun dumpAsync(fd: FileDescriptor, args: Array<out String>?) = Unit
        override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = false
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            if (!alive) throw android.os.RemoteException("dead")
            recipients += recipient
        }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            if (!recipients.remove(recipient)) throw NoSuchElementException("not linked")
            return true
        }
    }

    private var clock = 10_000L
    private fun watch() = HelperDeathWatch(now = { clock })
    private val handoffPath = CallEndLines.CAPTURE_PATH_HANDOFF
    private val directPath = CallEndLines.CAPTURE_PATH_DAEMON_DIRECT

    @Test
    fun `a call that was never watched says not_watched and writes no death line`() {
        val w = watch()
        w.noteDeath()
        assertNull(w.death)
        assertNull(w.finish(directPath, diedNow = true))
        assertEquals(" helper_died=not_watched", HelperDeath.verdictPart(w.death, w.diedAtMs).render())
    }

    @Test
    fun `a direct call whose helper lived says no and writes no death line`() {
        val w = watch().also { it.armDirect() }
        clock += 60_000L
        assertNull(w.finish(directPath))
        assertEquals(HelperDeath.NONE, w.death)
        assertEquals(" helper_died=no", HelperDeath.verdictPart(w.death, w.diedAtMs).render())
    }

    @Test
    fun `a direct call whose helper died mid-call is cut there at the first moment it was noticed`() {
        val w = watch().also { it.armDirect() }
        clock += 5_000L
        w.noteDeath()
        clock += 30_000L
        val line = w.finish(directPath, diedNow = true)!!.render()
        assertEquals(HelperDeath.DIRECT_CUT, w.death)
        assertEquals(5_000L, w.diedAtMs)
        assertEquals("recorder helper died mid-call: helper_died_at_ms=5000 path=daemon direct AudioRecord; the recording was cut there, resilient recording would have kept it", line)
        assertEquals(" helper_died=direct_cut helper_died_at_ms=5000", HelperDeath.verdictPart(w.death, w.diedAtMs).render())
    }

    @Test
    fun `a direct call whose helper was found gone only at release is cut at the release`() {
        val w = watch().also { it.armDirect() }
        clock += 42_000L
        assertTrue(w.finish(directPath, diedNow = true)!!.render().contains("helper_died_at_ms=42000 "))
        assertEquals(HelperDeath.DIRECT_CUT, w.death)
    }

    @Test
    fun `a handoff call whose helper died mid-call went on and the death link is removed at the end`() {
        val b = FakeBinder()
        val w = watch().also { it.armHandoff(b) }
        assertEquals(1, b.recipients.size)
        clock += 7_000L
        b.die()
        clock += 50_000L
        val line = w.finish(handoffPath)!!.render()
        assertEquals(HelperDeath.HANDOFF_CONTINUED, w.death)
        assertEquals(7_000L, w.diedAtMs)
        assertEquals("recorder helper died mid-call: helper_died_at_ms=7000 path=handoff (resilient); the app's own capture went on, resilient recording kept the call", line)
        assertEquals(" helper_died=handoff_continued helper_died_at_ms=7000", HelperDeath.verdictPart(w.death, w.diedAtMs).render())
    }

    @Test
    fun `a handoff call whose helper lived says no and leaves no link behind`() {
        val b = FakeBinder()
        val w = watch().also { it.armHandoff(b) }
        clock += 60_000L
        assertNull(w.finish(handoffPath))
        assertEquals(HelperDeath.NONE, w.death)
        assertTrue(b.recipients.isEmpty())
    }

    @Test
    fun `a helper already dead when the handoff established is a death at the start`() {
        val w = watch().also { it.armHandoff(FakeBinder(alive = false)) }
        clock += 20_000L
        assertTrue(w.finish(handoffPath)!!.render().startsWith("recorder helper died mid-call: helper_died_at_ms=0 "))
        assertEquals(HelperDeath.HANDOFF_CONTINUED, w.death)
    }

    @Test
    fun `a helper death after the handoff capture already ended saved nothing and is not counted`() {
        val b = FakeBinder()
        val w = watch().also { it.armHandoff(b) }
        clock += 3_000L
        w.captureEnded()
        b.die()
        assertNull(w.finish(handoffPath))
        assertEquals(HelperDeath.NONE, w.death)
    }

    @Test
    fun `the death line is written once per call and the first arm decides the path`() {
        val w = watch().also { it.armHandoff(FakeBinder()) }
        w.armDirect()
        w.noteDeath()
        assertTrue(w.finish(handoffPath)!!.render().contains("resilient recording kept the call"))
        assertNull(w.finish(handoffPath, diedNow = true))
        assertEquals(HelperDeath.HANDOFF_CONTINUED, w.death)
    }

    @Test
    fun `the verdict line carries the helper field after thread_died`() {
        val facts = CallFacts(path = CapturePath.HANDOFF, finish = FinishState.FINALISED, sizeBytes = 100_000L, track = null, connection = Connection.Yes(0L), helperDeath = HelperDeath.HANDOFF_CONTINUED, helperDiedAtMs = 7_000L)
        val text = CallVerdict.evidence(facts, CallVerdict.judge(facts)).render()
        assertTrue(text, text.contains("thread_died=false helper_died=handoff_continued helper_died_at_ms=7000"))
        val unwatched = facts.copy(helperDeath = null, helperDiedAtMs = -1L)
        assertTrue(CallVerdict.evidence(unwatched, CallVerdict.judge(unwatched)).render().contains("thread_died=false helper_died=not_watched"))
    }
}
