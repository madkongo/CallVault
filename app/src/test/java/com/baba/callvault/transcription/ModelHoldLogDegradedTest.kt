/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.testing.IsolatedDbRule
import java.io.File
import java.io.IOException
import java.io.Reader
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #576 round 4: a model hold log that could be read only in part is a DEGRADED load. It is not cached (read again next time),
 * never compacted from (that would write only what was read and lose the rest), and a removal of a key that was not read still reaches
 * the file. Each failure (a read that stopped, an unreadable line, a compaction that failed) is told in the always-on log. Round 5: a put after
 * a partial read appends nothing and returns false (A3), and the partial read is told once per process per failure (defect 2).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModelHoldLogDegradedTest {

    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val file get() = ModelHoldLog.fileFor(context)

    @Before
    fun setUp() {
        QueueTestKit.reset(context)
    }

    @After
    fun tearDown() {
        ModelHoldLog.resetForTest(context)
        File(file.parentFile, file.name + ".tmp").deleteRecursively()
        QueueTestKit.reset(context)
    }

    private fun line(key: String) = JSONObject().put("key", key).put("name", key.substring(2)).put("afterCall", true).put("holdReason", "MODEL").toString()

    private fun write(vararg keys: String) = file.writeText(keys.joinToString("") { "\n" + line(it) })

    /** What a new process sees: the cache is dropped, the file and the seams stay. */
    private fun restart() {
        val keepFile = ModelHoldLog.fileFor
        ModelHoldLog.resetForTest()
        ModelHoldLog.fileFor = keepFile
    }

    /** A disk that fails after [served] characters. */
    private fun failAfter(served: Int) {
        ModelHoldLog.readerFor = { f ->
            val inner = f.reader(Charsets.UTF_8)
            var given = 0
            object : Reader() {
                override fun read(buffer: CharArray, off: Int, len: Int): Int {
                    if (given >= served) throw IOException("disk")
                    val n = inner.read(buffer, off, minOf(len, served - given))
                    if (n > 0) given += n
                    return n
                }
                override fun close() = inner.close()
            }
        }
    }

    private fun prefixLength(count: Int) = file.readText().split("\n").drop(1).take(count).sumOf { it.length + 1 } + 1

    private fun keysNow(): Set<String> = ModelHoldLog.readAll(context).keys

    @Test
    fun `a put after a partial read adds nothing, says it did not, and never loses the holds that were not read`() {
        write("a:a.ogg", "a:b.ogg", "a:c.ogg")
        restart()
        failAfter(prefixLength(1))
        val before = file.readText()

        assertFalse(
            "a hold was reported in a log that could not be read whole",
            ModelHoldLog.put(context, "a:d.ogg", JSONObject().put("name", "d.ogg").put("afterCall", true).put("holdReason", "MODEL")),
        )

        assertEquals("a line was appended for a hold that was reported as not written", before, file.readText())
        ModelHoldLog.readerFor = { it.reader(Charsets.UTF_8) }
        restart()
        assertEquals(setOf("a:a.ogg", "a:b.ogg", "a:c.ogg"), keysNow())
    }

    @Test
    fun `a read that keeps failing is told once per process with how far it got, however many holds come`() {
        write("a:a.ogg", "a:b.ogg")
        restart()
        failAfter(prefixLength(1))

        repeat(5) { keysNow() }
        ModelHoldLog.put(context, "a:d.ogg", JSONObject().put("name", "d.ogg").put("afterCall", true).put("holdReason", "MODEL"))

        val told = Regex("model hold log read only in part").findAll(QueueTestKit.timeline(context)).count()
        assertEquals(QueueTestKit.timeline(context), 1, told)
        assertTrue(QueueTestKit.timeline(context), QueueTestKit.timeline(context).contains("after 1 line(s)"))
    }

    @Test
    fun `a partial read is not cached, so the next call reads the whole log`() {
        write("a:a.ogg", "a:b.ogg", "a:c.ogg")
        restart()
        failAfter(prefixLength(1))
        assertEquals(setOf("a:a.ogg"), keysNow())

        ModelHoldLog.readerFor = { it.reader(Charsets.UTF_8) }

        assertEquals("the partial answer was kept", setOf("a:a.ogg", "a:b.ogg", "a:c.ogg"), keysNow())
    }

    @Test
    fun `a log that was read in part is never compacted, so no hold that was not read is dropped`() {
        // 90 lines of one key, then ten more holds: a compaction from what was read first would write only the first key.
        file.writeText((1..90).joinToString("") { "\n" + line("a:a.ogg") } + (1..10).joinToString("") { "\n" + line("a:z$it.ogg") })
        restart()
        failAfter(prefixLength(80))

        assertFalse(ModelHoldLog.put(context, "a:new.ogg", JSONObject().put("name", "new.ogg").put("afterCall", true).put("holdReason", "MODEL")))

        ModelHoldLog.readerFor = { it.reader(Charsets.UTF_8) }
        restart()
        val keys = keysNow()
        assertTrue("the ten holds that were not read were lost: $keys", (1..10).all { "a:z$it.ogg" in keys })
        assertFalse("a hold reported as not written is in the log", "a:new.ogg" in keys)
    }

    @Test
    fun `a removal of a key that was not read still reaches the file`() {
        write("a:a.ogg", "a:b.ogg", "a:c.ogg")
        restart()
        failAfter(prefixLength(1))

        assertTrue(ModelHoldLog.remove(context, listOf("a:b.ogg")))

        ModelHoldLog.readerFor = { it.reader(Charsets.UTF_8) }
        restart()
        assertEquals("the unread hold was not removed", setOf("a:a.ogg", "a:c.ogg"), keysNow())
    }

    @Test
    fun `a read that stops part-way is told in the always-on log`() {
        write("a:a.ogg", "a:b.ogg")
        restart()
        failAfter(prefixLength(1))

        keysNow()

        assertTrue(QueueTestKit.timeline(context), QueueTestKit.timeline(context).contains("model hold log read only in part"))
    }

    @Test
    fun `an unreadable line is skipped and told in the always-on log`() {
        file.writeText("\n" + line("a:a.ogg") + "\n{not json at all\n" + line("a:b.ogg"))
        restart()

        assertEquals(setOf("a:a.ogg", "a:b.ogg"), keysNow())

        assertTrue(QueueTestKit.timeline(context), QueueTestKit.timeline(context).contains("model hold log: 1 unreadable line(s) skipped"))
    }

    @Test
    fun `a compaction that fails is told, loses nothing, and is not tried and told again at the very next write`() {
        file.writeText((1..100).joinToString("") { "\n" + line("a:a.ogg") })
        restart()
        // A directory where the temporary file belongs: it cannot be created.
        File(file.parentFile, file.name + ".tmp").mkdirs()

        assertTrue(ModelHoldLog.put(context, "a:b.ogg", JSONObject().put("name", "b.ogg").put("afterCall", true).put("holdReason", "MODEL")))
        assertTrue(ModelHoldLog.put(context, "a:c.ogg", JSONObject().put("name", "c.ogg").put("afterCall", true).put("holdReason", "MODEL")))

        val told = Regex("model hold log not compacted").findAll(QueueTestKit.timeline(context)).count()
        assertEquals(QueueTestKit.timeline(context), 1, told)
        restart()
        assertEquals(setOf("a:a.ogg", "a:b.ogg", "a:c.ogg"), keysNow())
        assertFalse(file.readText().isEmpty())
    }
}
