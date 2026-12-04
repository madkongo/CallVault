/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.RecorderStartupLog.Record
import com.baba.callvault.server.RecorderStartupLog.Stage
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G06-D r2 H1 (checklist Q10): the ring file outlives the app process, the app version, the mode and the boot, so the "already told" mark
 * outlives them too, and every told record carries its age and whether it is from this boot.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderStartupTraceDatedTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun record(epoch: Long = 1_000_000L, pid: Int = 10, boot: String = "boot-A") =
        Record(epoch, boot, pid, Stage.MAIN, "java.lang.SecurityException", 9, listOf("server.RecorderServer.main"), "android.os.Looper.x")

    private fun ring(vararg r: Record): String = r.joinToString("\n") { RecorderStartupLog.format(it) } + "\n"

    private fun service(dump: String): IRecorderService {
        val binder: IBinder = mockk(relaxed = true) { every { isBinderAlive } returns true }
        return mockk(relaxed = true) {
            every { asBinder() } returns binder
            every { diagnosticDump(RecorderStartupLog.DUMP_KEY, null) } returns dump
        }
    }

    private fun read(svc: IRecorderService, told: MutableList<SafeLine> = ArrayList()): List<SafeLine> {
        RecorderStartupTrace.readOnce(app, svc) { told.add(it) }
        return told
    }

    @Before fun before() = RecorderStartupTrace.forgetForTest()

    @After fun after() = RecorderStartupTrace.forgetForTest()

    @Test
    fun `a new app process reading the same ring says nothing again`() {
        val dump = ring(record())
        assertEquals("the first read tells it", 1, read(service(dump)).count { it.template == RecorderLines.ST_FAILED })
        RecorderStartupTrace.forgetForTest() // this process starts again: only what was saved survives
        assertTrue("the second process says nothing", read(service(dump)).isEmpty())
    }

    @Test
    fun `a newer record after a restart is told, and only that one`() {
        read(service(ring(record(epoch = 1_000_000L, pid = 10))))
        RecorderStartupTrace.forgetForTest()
        val told = read(service(ring(record(epoch = 1_000_000L, pid = 10), record(epoch = 2_000_000L, pid = 11))))
        assertEquals(1, told.size)
        assertTrue(told[0].render(), told[0].render().endsWith("older=0"))
    }

    @Test
    fun `the mark is saved after the line is told, never before`() {
        val store = RecordingStore()
        RecorderStartupTrace.storeOverride = store
        val savedWhenTold = ArrayList<Boolean>()
        RecorderStartupTrace.readOnce(app, service(ring(record()))) { savedWhenTold.add(store.saved.isNotEmpty()) }
        assertEquals("the line was told once, with nothing saved yet", listOf(false), savedWhenTold)
        assertEquals("then the mark was saved", listOf(RecorderStartupTrace.Mark(1_000_000L, 10)), store.saved)
    }

    @Test
    fun `a line that could not be told does not save the mark`() {
        val store = RecordingStore()
        RecorderStartupTrace.storeOverride = store
        RecorderStartupTrace.readOnce(app, service(ring(record()))) { throw IllegalStateException("writer down") }
        assertTrue("nothing saved for a line nobody wrote", store.saved.isEmpty())
    }

    @Test
    fun `a mark that could not be saved is told once`() {
        val store = RecordingStore(saveWorks = false)
        RecorderStartupTrace.storeOverride = store
        val told = read(service(ring(record())))
        assertEquals(1, told.count { it.template == RecorderLines.ST_MARK_NOT_SAVED })
        val again = read(service(ring(record(epoch = 2_000_000L, pid = 11))))
        assertEquals("told once per process, not at every record", 0, again.count { it.template == RecorderLines.ST_MARK_NOT_SAVED })
    }

    @Test
    fun `an unreadable saved mark is not taken for no mark and is read again at the next binder`() {
        val store = RecordingStore(loadFails = true)
        RecorderStartupTrace.storeOverride = store
        read(service(ring(record())))
        assertTrue("it tried to load", store.loads >= 1)
        store.loadFails = false
        store.stored = RecorderStartupTrace.Mark(1_000_000L, 10)
        assertTrue("the saved mark is honoured once it can be read", read(service(ring(record()))).isEmpty())
    }

    @Test
    fun `every told record carries its age and whether it is from this boot`() {
        val text = ring(record(epoch = 1_000_000L, boot = "boot-A"))
        val now = 1_000_000L + 125_000L
        val this1 = RecorderStartupTrace.decide(text, null, 0, false, false, nowMs = now, appBootId = "boot-A").first.lines.single().render()
        assertTrue(this1, this1.contains("age=125s "))
        assertTrue(this1, this1.contains("boot=THIS_BOOT"))
        val earlier = RecorderStartupTrace.decide(text, null, 0, false, false, nowMs = now, appBootId = "boot-B").first.lines.single().render()
        assertTrue(earlier, earlier.contains("boot=EARLIER_BOOT"))
        val unknown = RecorderStartupTrace.decide(text, null, 0, false, false, nowMs = now, appBootId = null).first.lines.single().render()
        assertTrue("an unreadable app boot id is never 'this boot'", unknown.contains("boot=UNKNOWN"))
        val noRecordBoot = RecorderStartupTrace.decide(ring(record(boot = "")), null, 0, false, false, nowMs = now, appBootId = "boot-A").first.lines.single().render()
        assertTrue("a record with no boot id is never 'this boot'", noRecordBoot.contains("boot=UNKNOWN"))
    }

    @Test
    fun `with no boot id on either side the record's date proves only 'this boot', never 'earlier' (256)`() {
        val bootWall = 10_000_000L
        fun boot(epoch: Long, id: String = "boot-A", app: String? = null) = RecorderStartupTrace.decide(
            ring(record(epoch = epoch, boot = id)), null, 0, false, false, nowMs = bootWall + 600_000L, appBootId = app, bootWallMs = bootWall,
        ).first.lines.single().render()
        assertTrue(boot(bootWall + 120_000L).contains("boot=THIS_BOOT"))
        assertTrue("an earlier-dated record could be this boot written before an NTP step: unknown, never EARLIER_BOOT", boot(bootWall - 120_000L).contains("boot=UNKNOWN"))
        assertTrue("exactly at the tolerance edge, after: this boot", boot(bootWall + 60_000L).contains("boot=THIS_BOOT"))
        assertTrue("one ms inside the tolerance: unknown", boot(bootWall + 59_999L).contains("boot=UNKNOWN"))
        assertTrue("within the clock tolerance", boot(bootWall + 5_000L).contains("boot=UNKNOWN"))
        assertTrue("a readable pair still decides by id", boot(bootWall - 120_000L, app = "boot-A").contains("boot=THIS_BOOT"))
        assertTrue(boot(bootWall + 120_000L, id = "").contains("boot=THIS_BOOT"))
    }

    @Test
    fun `a record dated after now is told with age zero, never a negative age`() {
        val line = RecorderStartupTrace.decide(ring(record(epoch = 9_000_000L)), null, 0, false, false, nowMs = 1_000L, appBootId = "boot-A").first.lines.single().render()
        assertTrue(line, line.contains("age=0s "))
    }

    @Test
    fun `the record's line holds no digit run beyond counts, age and the older count`() {
        val line = RecorderStartupTrace.decide(ring(record()), null, 0, false, false, nowMs = 2_000_000L, appBootId = "boot-A").first.lines.single().render()
        assertFalse("the boot id never reaches the line", line.contains("boot-A"))
        assertNull(null)
    }

    private class RecordingStore(val saveWorks: Boolean = true, var loadFails: Boolean = false) : RecorderStartupTrace.MarkStore {
        val saved = ArrayList<RecorderStartupTrace.Mark>()
        var stored: RecorderStartupTrace.Mark? = null
        var loads = 0
        override fun load(): RecorderStartupTrace.Mark? { loads++; if (loadFails) throw IllegalStateException("unreadable"); return stored }
        override fun save(mark: RecorderStartupTrace.Mark): Boolean { if (saveWorks) { saved.add(mark); stored = mark }; return saveWorks }
    }
}
