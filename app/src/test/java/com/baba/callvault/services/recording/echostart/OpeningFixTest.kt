/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.echostart

import android.content.Context
import android.content.ContextWrapper
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.echo.OpeningAnswer
import com.baba.callvault.server.echo.OpeningLine
import com.baba.callvault.system.storage.LiveStagingFiles
import com.baba.callvault.system.storage.OrphanStop
import com.baba.callvault.system.storage.StagingNote
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** BabApps #698, design §6 tests 8, 9, 12 and 13: the staged recording is corrected whole, or not one byte of it changes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OpeningFixTest {

    @get:Rule val tmp = TemporaryFolder()

    private val app: Context = ApplicationProvider.getApplicationContext()
    private val log = CopyOnWriteArrayList<String>()
    private val recorded = ByteArray(5_000) { (it * 7).toByte() }
    private lateinit var staging: File
    private lateinit var world: FakeFixWorld

    @Before fun setUp() {
        staging = tmp.newFile("rec_stage_1.tmp").apply { writeBytes(recorded) }
        world = FakeFixWorld(File(tmp.root, "echo_start"))
    }

    @After fun tearDown() = LiveStagingFiles.clearForTest()

    private fun fix(ready: OpeningLine.Ready = FakeFixWorld.ready(), limitMs: Long = OpeningFix.FIX_MS) =
        OpeningFix(world, limitMs) { log += it.render() }.run(staging, ready)

    /** The recording is byte for byte what the recorder wrote, nothing of the fix is left, and the log says why. */
    private fun assertKept(reason: String) {
        assertArrayEquals("$log", recorded, staging.readBytes())
        assertTrue("$log", log.last { it.startsWith("echo start:") }.startsWith("echo start: kept as recorded, reason=$reason"))
        assertEquals("nothing left behind", emptyList<String>(), world.folder.list().orEmpty().toList())
    }

    @Test
    fun `a good second encode takes the recording's place`() {
        assertTrue(fix())
        assertArrayEquals(FakeFixWorld.FIXED, staging.readBytes())
        assertEquals(listOf("mark", "read 7", "encode", "write 215", "check"), world.steps.toList())
        assertEquals("echo start: started rule=A delayMs=270", log.first())
        assertTrue("$log", log.last().startsWith("echo start: fixed rule=A delayMs=270 swapFrames=215 took="))
        assertEquals(emptyList<String>(), world.folder.list().orEmpty().toList())
    }

    @Test
    fun `under rule B every frame of the recording is swapped`() {
        assertTrue(fix(FakeFixWorld.ready(OpeningLine.Rule.B)))
        assertTrue("${world.steps}", "write 400" in world.steps)
    }

    @Test
    fun `test 8 every refusal of the swap and of its read-back keeps the recording`() {
        for (refusal in FrameSwapRules.Refusal.entries) {
            world.writeRefusal = refusal
            assertFalse(fix())
            assertKept(refusal.name)
            world.writeRefusal = null
            world.checkRefusal = refusal
            assertFalse(fix())
            assertKept(refusal.name)
            world.checkRefusal = null
        }
    }

    @Test
    fun `test 8 an encode one frame early or late, or of other sound, keeps the recording`() {
        for (late in listOf(960, -960, 1_024, -1_024, 1, -1)) {
            world.openingLate = late
            assertFalse("$late samples", fix())
            assertKept("lag")
        }
        world.openingLate = 0
        world.openingSound = ShortArray(19_200) { (it * 7_919 % 8_000).toShort() }
        assertFalse(fix())
        assertKept("lag")
    }

    @Test
    fun `test 8 without a stretch to compare rule A keeps the recording, and rule B goes on`() {
        world.read = { _, pcm -> pcm.writeBytes(ByteArray(FakeFixWorld.PCM_FRAMES * 2)); FakeFixWorld.ok(checkFrom = null) }
        assertFalse(fix())
        assertKept("no-check")
        assertFalse("nothing was encoded for it", "encode" in world.steps)
        assertTrue(fix(FakeFixWorld.ready(OpeningLine.Rule.B)))
    }

    @Test
    fun `test 8 a stretch that decodes to too little sound is no proof under rule A`() {
        world.openingSound = ShortArray(3_000)
        assertFalse(fix())
        assertKept("no-check")
    }

    @Test
    fun `test 8 too little space keeps the recording before anything is written`() {
        world.free = { 2L * recorded.size + OpeningFix.SPARE_BYTES - 1 }
        assertFalse(fix())
        assertKept("space")
        assertEquals(emptyList<String>(), world.steps.toList())
        world.free = { 2L * recorded.size + OpeningFix.SPARE_BYTES }
        assertTrue(fix())
    }

    @Test
    fun `test 8 an opening that is gone, failed or cut short keeps the recording`() {
        world.read = { _, _ -> OpeningAnswer.GONE }
        assertFalse(fix())
        assertKept("gone")
        world.read = { _, _ -> null }
        assertFalse(fix())
        assertKept("read")
        world.read = { _, pcm -> pcm.writeBytes(ByteArray(100)); FakeFixWorld.ok(checkFrom = 0) }
        assertFalse(fix())
        assertKept("read")
    }

    @Test
    fun `test 8 whatever a step throws, the recording stays and the log has the class`() {
        val faults = listOf<(FakeFixWorld) -> Unit>(
            { it.read = { _, _ -> throw android.os.DeadObjectException() } },
            { it.onEncode = { throw IllegalArgumentException("no such codec") } },
            { it.onEncode = { throw OutOfMemoryError() } },
            { it.onWrite = { throw IOException("No space left on device") } },
            { it.free = { throw SecurityException("x") } },
            { it.mark = { throw IllegalStateException("x") } },
        )
        for (fault in faults) {
            world = FakeFixWorld(world.folder).also(fault)
            assertFalse(fix())
            assertKept("error (")
            assertFalse("no message in the log", "codec" in log.last() || "device" in log.last())
        }
    }

    /** A worker that goes on although it was given up on and interrupted, as one inside a codec would. */
    private fun awaitThroughInterrupts(latch: CountDownLatch) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (latch.count > 0 && System.nanoTime() < until) {
            try { latch.await(until - System.nanoTime(), TimeUnit.NANOSECONDS) } catch (_: InterruptedException) { continue }
        }
    }

    @Test
    fun `test 9 past the deadline the recording is published as it is, and the late worker never touches it`() {
        val encoding = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        var worker: Thread? = null
        world.onWrite = { worker = Thread.currentThread(); encoding.countDown(); awaitThroughInterrupts(letGo) }
        assertFalse(fix(limitMs = 500))
        assertTrue(encoding.await(5, TimeUnit.SECONDS))
        assertArrayEquals(recorded, staging.readBytes())
        assertTrue("$log", log.last { it.startsWith("echo start:") }.endsWith("reason=timeout"))
        letGo.countDown()
        worker!!.join(10_000)
        assertFalse("the worker ended", worker!!.isAlive)
        assertArrayEquals("nor after the late worker finished", recorded, staging.readBytes())
    }

    @Test
    fun `test 9 a recorder that does not answer costs three seconds, not the call`() {
        val letGo = CountDownLatch(1)
        world.read = { _, _ -> letGo.await(20, TimeUnit.SECONDS); null }
        val startedAt = System.nanoTime()
        assertFalse(fix())
        val tookMs = (System.nanoTime() - startedAt) / 1_000_000
        letGo.countDown()
        assertTrue("$tookMs ms", tookMs in 2_900..8_000)
        assertKept("timeout")
    }

    // ---- test 12: the note ----

    @Test
    fun `test 12 the note says the call is complete before the recorder is asked, and a note that cannot be written stops nothing`() {
        StagingNote.fileFor(staging).writeText(StagingNote("content://f", "a.ogg", "audio/ogg", 1_000L).encode())
        val phone = OpeningFixPhone(app, mockk(relaxed = true))
        var atRead: StagingNote? = null
        world.mark = phone::markComplete
        val answer = world.read
        world.read = { id, pcm -> atRead = StagingNote.decode(StagingNote.fileFor(staging).readText()); answer(id, pcm) }
        assertTrue(fix())
        assertEquals(OrphanStop.CALL_ENDED, atRead?.orphanStop)
        assertTrue(atRead!!.appCall)

        world.read = answer
        StagingNote.fileFor(staging).delete()
        assertTrue("the recording is corrected all the same", fix())
        assertTrue("$log", log.any { "could not be marked complete" in it })
    }

    // ---- test 13: a phone call ----

    @Test
    fun `test 13 a phone call that is up before the fix stops it before anything is done`() {
        world.phoneCall = { true }
        assertFalse(fix())
        assertKept("phone-call")
        assertEquals(emptyList<String>(), world.steps.toList())
        world.phoneCall = { throw SecurityException("x") }
        assertFalse(fix())
        assertKept("phone-call")
    }

    @Test
    fun `test 13 a phone call that comes during the encode, or just before the swap, stops it`() {
        var isUp = false
        world.phoneCall = { isUp }
        world.onEncode = { goOn -> goOn(); isUp = true; goOn(); throw AssertionError("the encode went on") }
        assertFalse(fix())
        assertKept("phone-call")

        isUp = false
        world.onEncode = {}
        world.onWrite = { isUp = true }
        assertFalse(fix())
        assertKept("phone-call")
    }

    private fun isPhoneCallUp(managed: () -> Boolean, state: () -> Int): Boolean {
        val telecom = mockk<TelecomManager> { every { isInManagedCall } answers { managed() } }
        val telephony = mockk<TelephonyManager> { every { callState } answers { state() } }
        val context = object : ContextWrapper(app) {
            override fun getSystemService(name: String): Any? = when (name) {
                Context.TELECOM_SERVICE -> telecom
                Context.TELEPHONY_SERVICE -> telephony
                else -> super.getSystemService(name)
            }
        }
        return OpeningFixPhone(context, mockk<IRecorderService>()).isPhoneCallUp()
    }

    @Test
    fun `test 13 Telecom decides, an app call's own OFFHOOK is no phone call, and what cannot be read counts as one`() {
        val unreadable = { throw SecurityException("x") }
        assertTrue(isPhoneCallUp({ true }, { TelephonyManager.CALL_STATE_IDLE }))
        assertFalse(isPhoneCallUp({ false }, { TelephonyManager.CALL_STATE_OFFHOOK }))
        assertTrue(isPhoneCallUp(unreadable, { TelephonyManager.CALL_STATE_OFFHOOK }))
        assertTrue(isPhoneCallUp(unreadable, { TelephonyManager.CALL_STATE_RINGING }))
        assertFalse(isPhoneCallUp(unreadable, { TelephonyManager.CALL_STATE_IDLE }))
        assertTrue(isPhoneCallUp(unreadable, unreadable))
    }

    // ---- what a killed process leaves ----

    @Test
    fun `leftovers go at the next app start, but not under a live recording`() {
        val left = File(OpeningFix.folder(app), "3-1").apply { mkdirs(); File(this, "pcm").writeBytes(ByteArray(10)) }
        LiveStagingFiles.register(staging)
        OpeningFix.removeLeftovers(app) { log += it.render() }
        assertTrue(left.exists())
        LiveStagingFiles.release(staging)
        OpeningFix.removeLeftovers(app) { log += it.render() }
        assertFalse(left.exists())
        assertEquals("echo start: removed 1 leftover folder", log.single())
    }

    @Test
    fun `the next fix removes only leftovers no fix can still be using`() {
        val old = File(world.folder, "1-1").apply { mkdirs(); setLastModified(System.currentTimeMillis() - 61_000) }
        val recent = File(world.folder, "2-2").apply { mkdirs() }
        assertTrue(fix())
        assertFalse(old.exists())
        assertTrue(recent.exists())
    }
}
