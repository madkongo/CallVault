/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.callwatch

import android.content.Context
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.callwatch.CallWatchWire
import com.baba.callvault.system.storage.WaitingRecordings
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * rv-callwatch-build-gp H6 + sf HIGHs: no watch recording is ever lost. Through the real [CallWatchAdoption.run], real files in the app's
 * spare and held folders and the real waiting storage; only the recorder binder is a fake.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallWatchRescueTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val spare = CallWatchSpares.dir(ctx)
    private val held = File(ctx.filesDir, "callwatch/held")
    private val gate = CallWatchGate({ true }, { 5 })
    private val old = System.currentTimeMillis() - 600_000

    private fun svc(holds: String = "", sessions: String = ""): IRecorderService = mockk(relaxed = true) {
        every { callWatchSession() } returns "v1;sessions=$sessions"
        every { listSpares() } returns "v1;ids=$holds"
    }

    private fun write(dir: File, id: String, facts: String, mtime: Long = old) {
        dir.mkdirs()
        File(dir, "$id.audio").apply { writeBytes(ByteArray(2_048) { 1 }); setLastModified(mtime) }
        File(dir, "$id.journal").writeBytes(ByteArray(16))
        File(dir, "$id.facts").writeText("v=1;id=$id;$facts\n")
    }

    private val facts = "start_wall=${old - 60_000};dir=in;sub=unknown;flags=none;decision=none;codec=aac;end_wall=$old;end_cause=idle"

    private val pending = mutableListOf<Pair<Long, () -> Unit>>()

    @Before fun clean() {
        spare.deleteRecursively(); held.deleteRecursively(); WaitingRecordings.files(ctx).forEach { it.delete() }
        CallWatchAdoption.later = { ms, job -> pending += ms to job }
    }

    @After fun restore() {
        pending.toList().forEach { it.second() } // frees the one-queued slot for the next test
        pending.clear()
        CallWatchAdoption.later = { ms, job -> Thread({ Thread.sleep(ms); job() }).apply { isDaemon = true; start() } }
        CallWatchAdoption.trimMedia = { AndroidTrimMedia(it) }
    }

    @Test fun `a spare with audio that no recorder holds (reboot, update, recorder death) is rescued through the judge`() {
        write(spare, "d1", facts)
        CallWatchAdoption.run(ctx, svc(), gate)
        assertFalse(File(spare, "d1.audio").exists())
        assertEquals(1, WaitingRecordings.files(ctx).size)
    }

    @Test fun `a spare still being written (another host's live capture) is never touched`() {
        write(spare, "d2", facts, mtime = System.currentTimeMillis())
        CallWatchAdoption.run(ctx, svc(), gate)
        assertTrue(File(spare, "d2.audio").exists())
        assertEquals(0, WaitingRecordings.files(ctx).size)
    }

    @Test fun `a spare the recorder still holds is left to the recorder`() {
        write(spare, "d3", facts)
        CallWatchAdoption.run(ctx, svc(holds = "d3:LIVE"), gate)
        assertTrue(File(spare, "d3.audio").exists())
    }

    @Test fun `an unreachable recorder means nothing on disk is touched`() {
        write(spare, "d4", facts)
        val dead: IRecorderService = mockk { every { callWatchSession() } throws android.os.DeadObjectException(); every { listSpares() } throws android.os.DeadObjectException() }
        CallWatchAdoption.run(ctx, dead, gate)
        assertTrue(File(spare, "d4.audio").exists())
    }

    @Test fun `the recorder forgets an ENDED spare only after the app has taken it`() {
        write(spare, "e1", facts)
        val s = svc(holds = "e1:ENDED", sessions = "e1:ENDED")
        every { s.adoptSession("e1") } returns Bundle().apply { putString(CallWatchWire.KEY_FACTS, "v=1;id=e1;$facts") }
        CallWatchAdoption.run(ctx, s, gate)
        assertEquals(1, WaitingRecordings.files(ctx).size)
        verify(exactly = 1) { s.discardWatchSession("e1") }
    }

    @Test fun `an ENDED spare already moved by an earlier run is confirmed, never published twice`() {
        val s = svc(holds = "e2:ENDED", sessions = "e2:ENDED")
        every { s.adoptSession("e2") } returns Bundle().apply { putString(CallWatchWire.KEY_FACTS, "v=1;id=e2;$facts") }
        CallWatchAdoption.run(ctx, s, gate)
        assertEquals(0, WaitingRecordings.files(ctx).size)
        verify(exactly = 1) { s.discardWatchSession("e2") }
    }

    @Test fun `a held call is re-judged on every pass, a skip decided since is deleted`() {
        write(held, "h1", "$facts;discard=1")
        CallWatchAdoption.run(ctx, svc(), gate)
        assertFalse(File(held, "h1.audio").exists())
    }

    @Test fun `a held call that still cannot be judged stays held and is counted`() {
        write(held, "h2", facts.replace("flags=none", "flags=rules_pending"))
        CallWatchAdoption.run(ctx, svc(), gate)
        assertTrue(File(held, "h2.audio").exists())
        assertEquals(1, CallWatchAdoption.heldCount(ctx))
    }

    @Test fun `N2 - a rescued AAC spare carries its journal to waiting storage, named as the repair expects`() {
        write(spare, "j1", facts.replace(";end_cause=idle", ""))
        File(spare, "j1.journal").writeBytes(ByteArray(64) { 7 })
        CallWatchAdoption.run(ctx, svc(), gate)
        val waiting = WaitingRecordings.files(ctx).single()
        val journal = com.baba.callvault.media.journal.AacJournal.fileFor(waiting)
        assertTrue("journal beside ${waiting.name}", journal.exists())
        assertEquals(64L, journal.length())
        assertFalse(File(spare, "j1.journal").exists())
    }

    @Test fun `N2 - a spare skipped for the quiet rule (fast reboot) gets one later pass, which rescues it`() {
        write(spare, "q1", facts, mtime = System.currentTimeMillis())
        CallWatchAdoption.run(ctx, svc(), gate)
        assertTrue(File(spare, "q1.audio").exists())
        assertEquals(1, pending.size)
        assertTrue(pending.single().first >= CallWatchAdoption.RESCUE_QUIET_MS)
        CallWatchAdoption.run(ctx, svc(), gate) // a second pass meanwhile queues nothing more
        assertEquals(1, pending.size)
        File(spare, "q1.audio").setLastModified(old)
        val job = pending.removeAt(0).second
        job()
        assertFalse(File(spare, "q1.audio").exists())
        assertEquals(1, WaitingRecordings.files(ctx).size)
        assertTrue(pending.isEmpty()) // the later pass never queues another
    }

    @Test fun `7a - adoption publishes a quiet-rule end trimmed to 2 s after the hang-up`() {
        CallWatchAdoption.trimMedia = {
            object : CallWatchTrim.Media {
                override fun durationMs(file: File): Long? = file.length() * 100 // 2 048 bytes = 204.8 s
                override fun cut(src: File, endMs: Long, out: File) { out.writeBytes(src.readBytes().copyOf((endMs / 100).toInt())) }
            }
        }
        write(spare, "t1", "$facts;tail_ms=35000")
        CallWatchAdoption.run(ctx, svc(), gate)
        assertEquals((204_800L - 33_000L) / 100, WaitingRecordings.files(ctx).single().length())
    }
}
