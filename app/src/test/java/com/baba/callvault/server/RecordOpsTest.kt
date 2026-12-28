/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.IBinder
import android.os.Parcel
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.server.RecordOps.Holder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * BabApps #579 design D17, T-33: who holds RECORD_AUDIO running, read in the recorder. One filtered AppOps binder call per poll, capped at 150 ms;
 * push with seeding, replay and a drift check; never a dump.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordOpsTest {

    @After fun reset() = BoundedCall.forgetForTest()

    // ---- The phone's AppOps service, faked at its binder interface (the reflection reads these by name). ----
    class FakeOpEntry(private val op: Int, private val running: Boolean) {
        fun getOp(): Int = op
        fun isRunning(): Boolean = running
    }
    class FakePackageOps(private val uid: Int, private val pkg: String, private val ops: List<Any>) {
        fun getUid(): Int = uid
        fun getPackageName(): String = pkg
        fun getOps(): List<Any> = ops
    }
    class FakeAppOps(private val delayMs: Long = 0, private val answer: List<Any>?) {
        val asked = ArrayList<IntArray?>()
        fun getPackagesForOps(ops: IntArray?): List<Any>? { asked += ops; if (delayMs > 0) Thread.sleep(delayMs); return answer }
    }
    class NoMethodAppOps

    private val rec = AppOpsRecordSource.OP_RECORD_AUDIO
    private fun pkg(uid: Int, name: String, running: Boolean) = FakePackageOps(uid, name, listOf(FakeOpEntry(rec, running)))

    @Test
    fun `a poll asks AppOps for RECORD_AUDIO only, in one call, and keeps only the running holders`() {
        val fake = FakeAppOps(answer = listOf(pkg(10_100, "com.a", running = true), pkg(10_200, "com.b", running = false)))
        val holders = AppOpsRecordSource { fake }.poll()
        assertEquals(1, fake.asked.size)
        assertEquals(listOf(rec), fake.asked.single()?.toList())
        assertEquals(setOf(Holder(10_100, "com.a")), holders)
    }

    @Test
    fun `a poll slower than the 150 ms cap is unread, never an empty set`() {
        val fake = FakeAppOps(delayMs = 200, answer = listOf(pkg(10_100, "com.a", running = true)))
        val t0 = System.nanoTime()
        assertNull(AppOpsRecordSource { fake }.poll())
        assertTrue("it returned at the cap", (System.nanoTime() - t0) / 1_000_000 < 200)
        Thread.sleep(100) // let the slow fake finish before the next test
    }

    @Test
    fun `a service without the method, or an entry that does not read, is unread`() {
        assertNull(AppOpsRecordSource { NoMethodAppOps() }.poll())
        val broken = FakeAppOps(answer = listOf(pkg(10_100, "com.a", running = true), "not a PackageOps"))
        assertNull(AppOpsRecordSource { broken }.poll())
    }

    // ---- The push set, with the source faked. ----
    private class FakeSource(var canWatch: Boolean = true) : RecordOps.Source {
        var polls = 0
        var answer: () -> Set<Holder>? = { emptySet() }
        var change: ((Holder, Boolean) -> Unit)? = null
        override fun poll(): Set<Holder>? { polls++; return answer() }
        override fun watch(onChange: (Holder, Boolean) -> Unit, onBroken: () -> Unit): Boolean { change = onChange; return canWatch }
    }

    private val a = Holder(10_100, "com.a")
    private val b = Holder(10_200, "com.b")
    private val x = Holder(10_300, "com.x")
    private var now = 0L

    @Test
    fun `seeding replays the callbacks that came in while the seeding poll ran`() {
        val src = FakeSource()
        val ops = RecordOps(src) { now }
        src.answer = { src.change!!(b, true); src.change!!(a, false); setOf(a) }
        val first = ops.read()
        assertEquals(setOf(b), first.holders)
        assertTrue(first.push)
    }

    @Test
    fun `after seeding, callbacks keep the set and reads cost no poll`() {
        val src = FakeSource()
        val ops = RecordOps(src) { now }
        src.answer = { setOf(a) }
        ops.read()
        src.change!!(b, true)
        src.change!!(a, false)
        now = 60_000L
        assertEquals(setOf(b), ops.read().holders)
        assertEquals(1, src.polls)
    }

    @Test
    fun `a re-seed that disagrees with the push set switches the host to poll mode for its life`() {
        val src = FakeSource()
        val ops = RecordOps(src) { now }
        src.answer = { setOf(a) }
        ops.read()
        now = RecordOps.RESEED_MS
        src.answer = { setOf(a, x) } // x holds the op but no callback said so
        val reseed = ops.read()
        assertFalse(reseed.push)
        assertEquals(setOf(a, x), reseed.holders)
        now += 1_000L
        ops.read()
        assertEquals("poll mode: every read polls", 3, src.polls)
        assertTrue(ops.field(1_000).endsWith(";recsrc=poll"))
    }

    @Test
    fun `a re-seed whose difference a callback explains stays in push mode`() {
        val src = FakeSource()
        val ops = RecordOps(src) { now }
        src.answer = { setOf(a) }
        ops.read()
        now = RecordOps.RESEED_MS
        src.answer = { src.change!!(x, true); setOf(a, x) }
        assertTrue(ops.read().push)
        now += 1_000L
        assertEquals(setOf(a, x), ops.read().holders)
        assertEquals(2, src.polls)
    }

    @Test
    fun `the field lists app uids only, never the host or a platform uid, dash for none, unread when the read failed`() {
        val src = FakeSource(canWatch = false)
        val ops = RecordOps(src) { now }
        src.answer = { setOf(a, Holder(2_000, "com.android.shell"), Holder(1_041, "audioserver"), Holder(10_999, "host.self")) }
        assertEquals(";rec=10100:com.a;recsrc=poll", ops.field(10_999))
        src.answer = { setOf(Holder(10_999, "host.self")) }
        assertEquals(";rec=-;recsrc=poll", ops.field(10_999))
        src.answer = { null }
        assertEquals(";rec=unread;recsrc=poll", ops.field(10_999))
    }

    // ---- The callback's wire shape. ----
    private fun parcel(android12: Boolean, active: Boolean): Parcel = Parcel.obtain().apply {
        writeInterfaceToken(AppOpsRecordSource.CALLBACK_DESCRIPTOR)
        writeInt(rec); writeInt(10_100); writeString("com.a")
        if (android12) { writeString(null); writeInt(if (active) 1 else 0); writeInt(0); writeInt(-1) } else writeInt(if (active) 1 else 0)
        setDataPosition(0)
    }

    @Test
    fun `a callback in the Android 12 shape changes the set, one in the Android 11 shape breaks push`() {
        val changes = ArrayList<Pair<Holder, Boolean>>()
        var broken = 0
        val binder = AppOpsRecordSource.callbackBinder({ h, on -> changes += h to on }, { broken++ })
        binder.transact(IBinder.FIRST_CALL_TRANSACTION, parcel(android12 = true, active = true), null, IBinder.FLAG_ONEWAY)
        assertEquals(listOf(a to true), changes)
        binder.transact(IBinder.FIRST_CALL_TRANSACTION, parcel(android12 = false, active = true), null, IBinder.FLAG_ONEWAY)
        assertEquals("the 11 shape is never read as a change", 1, changes.size)
        assertEquals(1, broken)
    }

    @Test
    fun `wrong callback shapes break push without changing the holder set`() {
        val changes = mutableListOf<Pair<Holder, Boolean>>()
        var broken = 0
        val binder = AppOpsRecordSource.callbackBinder({ h, on -> changes += h to on }, { broken++ })
        // A short parcel can also fail inside readString. A valid prefix with an extra
        // word reaches the explicit shape check even on runtimes that throw on underflow.
        val extended = parcel(android12 = true, active = true).apply {
            setDataPosition(dataSize())
            writeInt(42)
            setDataPosition(0)
        }
        listOf(parcel(android12 = false, active = false), extended).forEachIndexed { index, data ->
            try {
                binder.transact(IBinder.FIRST_CALL_TRANSACTION, data, null, IBinder.FLAG_ONEWAY)
                assertEquals(index + 1, broken)
                assertTrue(changes.isEmpty())
            } finally {
                data.recycle()
            }
        }
    }

    // ---- The GH #97 class: never a dump. ----
    @Test
    fun `no judge file runs an AppOps dump or names the service by string`() {
        val root = File("src/main/java/com/baba/callvault")
        val files = listOf("server/RecordOps.kt", "server/AppOpsRecordSource.kt", "server/VoipJudgeRead.kt", "server/VoipJudgeTelecom.kt",
            "server/VoipCallCandidates.kt", "server/VoipCallCandidatesReads.kt", "services/recording/VoipOwnersReader.kt").map { File(root, it) } +
            (File(root, "services/recording").listFiles { f -> f.name.startsWith("VoipJudge") }?.toList().orEmpty())
        assertTrue(files.all { it.isFile })
        for (f in files) {
            val text = f.readText()
            assertFalse("${f.name} runs an AppOps dump", text.contains("dumpsys appops", ignoreCase = true))
            assertFalse("${f.name} names the AppOps service by string", text.contains("\"appops\""))
        }
    }

    @Test fun invalidReseedCannotHideAnActiveRecorder() {
        for (overflow in listOf(false, true)) {
            val src = FakeSource()
            val ops = RecordOps(src) { now }
            src.answer = { setOf(a) }
            assertEquals(setOf(a), ops.read().holders)
            now += RecordOps.RESEED_MS
            src.answer = {
                if (overflow) repeat(257) { src.change!!(a, true) }
                src.change!!(b, true)
                if (overflow) setOf(a) else null
            }
            assertEquals(";rec=unread;recsrc=push", ops.field(2000))
            src.answer = { setOf(a, b) }
            assertEquals(setOf(a, b), ops.read().holders)
            assertEquals(3, src.polls)
        }
    }

    @Test fun malformedPollIsUnread() {
        assertNull(AppOpsRecordSource { FakeAppOps(answer = null) }.poll())
        assertNull(AppOpsRecordSource { FakeAppOps(answer = listOf(pkg(-1, "", true))) }.poll())
    }
}
