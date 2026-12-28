/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import com.baba.callvault.transcription.cloud.FormatRefusal.Reading
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 "Cloud (E)": `FormatRefusalTest`: every classifier row, including format + model → NONE (M10), "audio too
 * long" → OTHER/NONE, and a body read timeout → NONE.
 */
@RunWith(RobolectricTestRunner::class) // CloudClientTest's fake poster parses a real org.json body
@Config(sdk = [35])
class FormatRefusalTest {

    private fun reading(status: Int, body: String) = FormatRefusal.classify(status, body).reading

    @Test
    fun `a 415 is a format refusal whatever its body says`() {
        assertEquals(Reading.FORMAT, reading(415, ""))
        assertEquals(Reading.FORMAT, reading(415, "model not found"))
    }

    @Test
    fun `a 400 naming only the format is a format refusal, for every format word`() {
        listOf(
            "file format", "audio format", "unsupported file", "invalid file", "could not decode", "codec", "mime",
            "content type", "content-type", "container", "ogg", "m4a", "opus",
        ).forEach { word ->
            assertEquals(word, Reading.FORMAT, reading(400, """{"error":{"message":"Bad: $word here"}}"""))
            assertEquals("$word, upper case", Reading.FORMAT, reading(400, "BAD: ${word.uppercase()}"))
        }
    }

    @Test
    fun `a 400 naming the language, the model, the length or the size and no format word is OTHER`() {
        listOf(
            "language 'xx' is not supported", "The model `whisper-9` does not exist", "audio too long",
            "maximum duration is 600 seconds", "request size exceeded",
        ).forEach { body -> assertEquals(body, Reading.OTHER, reading(400, body)) }
    }

    @Test
    fun `audio too long is never a format refusal, even next to a format word`() {
        assertEquals(Reading.OTHER, reading(400, "Audio file is too long"))
        assertEquals(Reading.NONE, reading(400, "Audio too long for an ogg upload"))
    }

    @Test
    fun `a format word next to a model word is NONE (M10)`() {
        val verdict = FormatRefusal.classify(400, "Invalid file format for model whisper-1")
        assertEquals(Reading.NONE, verdict.reading)
        assertEquals("file_format+model", verdict.token)
    }

    @Test
    fun `a bare, empty or unknown 400 is NONE, never a format refusal (H8)`() {
        assertEquals(Reading.NONE, reading(400, ""))
        assertEquals(Reading.NONE, reading(400, "Bad Request"))
        assertEquals(Reading.NONE, reading(400, """{"error":{"type":"invalid_request_error"}}"""))
    }

    @Test
    fun `statuses other than 400 and 415 are not read as refusals of the format`() {
        listOf(401, 404, 413, 422, 429, 500, 503).forEach { assertEquals("$it", Reading.NONE, reading(it, "unsupported file format")) }
    }

    @Test
    fun `the token is our own word, never text from the body`() {
        val verdict = FormatRefusal.classify(400, "Secret words: unsupported FILE here, call Dana")
        assertEquals("unsupported_file", verdict.token)
        assertEquals(null, FormatRefusal.classify(400, "Dana").token)
    }

    // ── The body read (ErrorBody) ──────────────────────────────────────────────────────────

    @Test
    fun `a body read timeout gives an empty body, which is NONE`() {
        val timingOut = object : InputStream() {
            override fun read(): Int = throw SocketTimeoutException("Read timed out")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw SocketTimeoutException("Read timed out")
        }
        val body = ErrorBody.read({ }) { timingOut }
        assertEquals("", body)
        assertEquals(Reading.NONE, reading(400, body))
    }

    @Test
    fun `the body has its own 5 s read timeout, set before the stream is opened`() {
        val events = mutableListOf<String>()
        ErrorBody.read({ events += "timeout=$it" }) { events += "open"; ByteArrayInputStream("x".toByteArray()) }
        assertEquals(listOf("timeout=5000", "open"), events.take(2))
    }

    @Test
    fun `the body is capped at 4 KB and a word past the cap is not seen`() {
        val long = "a".repeat(ErrorBody.MAX_BYTES) + " unsupported file"
        val body = ErrorBody.read({ }) { ByteArrayInputStream(long.toByteArray()) }
        assertEquals(ErrorBody.MAX_BYTES, body.length)
        assertEquals(Reading.NONE, reading(400, body))
        assertEquals("", ErrorBody.read({ }) { null })
    }

    // ── Through the client ─────────────────────────────────────────────────────────────────

    private val groq = CloudEndpoint.resolve(TranscriptionService.GROQ, null, null)!!

    private fun refusalOf(reply: HttpReply): CloudError = try {
        CloudTranscriptionClient { _, _, _ -> reply }.transcribe(groq, "k", byteArrayOf(1), null)
        throw AssertionError("expected a refusal")
    } catch (e: CloudError) {
        e
    }

    @Test
    fun `the client classifies the refusal's body and keeps none of its words`() {
        val error = refusalOf(HttpReply(400, "", errorBody = "Unsupported file: Dana's call"))
        assertEquals(Reading.FORMAT, error.refusal.reading)
        assertEquals("Unsupported file: Dana's call".length, error.bodyBytes)
        assertFalse("the server's words reached the message", error.message!!.contains("Dana"))
        assertEquals(CloudError.Kind.REJECTED, error.kind)
    }

    @Test
    fun `a bare 400 through the client reads NONE and stays a refusal, not a retry`() {
        val error = refusalOf(HttpReply(400, ""))
        assertEquals(Reading.NONE, error.refusal.reading)
        assertFalse(error.isRetryable)
    }

    @Test
    fun `a reply printed by mistake shows sizes, never the words`() {
        val printed = HttpReply(400, "", errorBody = "Dana said").toString()
        assertTrue(printed, !printed.contains("Dana"))
    }

    // ── Round 2 (G10E-R1-G-L3, L3k) ─────────────────────────────────────────────────────────

    @Test
    fun `a token matches whole words only, so ogg in logged or toggle is not a format word`() {
        assertEquals(Reading.NONE, reading(400, "request logged"))
        assertEquals(Reading.NONE, reading(400, "toggle the flag"))
        assertEquals(Reading.NONE, reading(400, "resized image"))
        assertEquals(Reading.FORMAT, reading(400, "unsupported codecs"))
        assertEquals(Reading.FORMAT, reading(400, "Bad file (ogg)."))
        assertEquals(Reading.OTHER, reading(400, "unknown models"))
    }

    @Test
    fun `the body's 5 s is a total deadline, not per read`() {
        var now = 0L
        val dripping = object : InputStream() {
            override fun read(): Int = 'a'.code
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                now += 1_000L // each read answers one byte after a second
                b[off] = 'a'.code.toByte()
                return 1
            }
        }
        assertEquals("", ErrorBody.read({ }, { now }) { dripping })
        assertTrue("stopped well before 4 KB of reads", now <= ErrorBody.READ_TIMEOUT_MS + 1_000L)
    }

    // Row 104 (BabApps #528): each blocking read waits at most the time LEFT to the deadline, so one slow read cannot run past it.
    @Test
    fun `a slow read is given only the time left, so the total stays inside the deadline`() {
        var now = 0L
        var timeoutMs = 0
        val slow = object : InputStream() {
            private var reads = 0
            override fun read(): Int = 'a'.code
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val takes = if (reads++ == 0) 4_000L else 4_500L // the body answers 4 s, then 4.5 s later
                if (takes > timeoutMs) { now += timeoutMs; throw java.net.SocketTimeoutException("read timed out") }
                now += takes
                b[off] = 'a'.code.toByte()
                return 1
            }
        }
        assertEquals("", ErrorBody.read({ timeoutMs = it }, { now }) { slow })
        assertTrue("took $now ms", now <= ErrorBody.READ_TIMEOUT_MS + 50L)
    }

    @Test
    fun `the time left is never zero or negative when set on the connection`() {
        var now = 0L
        val seen = mutableListOf<Int>()
        val drip = object : InputStream() {
            override fun read(): Int = 'a'.code
            override fun read(b: ByteArray, off: Int, len: Int): Int { now += 2_500L; b[off] = 'a'.code.toByte(); return 1 }
        }
        ErrorBody.read({ seen += it }, { now }) { drip }
        assertTrue(seen.toString(), seen.all { it in 1..ErrorBody.READ_TIMEOUT_MS })
    }

    // Row 104, round 2: the deadline is enforced from outside, so a read that ignores its timeout still ends.
    @Test
    fun `a read parked until the stream is closed ends at the deadline and the body counts as unread`() {
        val closed = java.util.concurrent.CountDownLatch(1)
        val disconnected = java.util.concurrent.CountDownLatch(1)
        val parked = object : InputStream() {
            override fun read(): Int = 'a'.code
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                closed.await() // ignores every timeout; only close() frees it
                throw java.io.IOException("closed")
            }
            override fun close() { closed.countDown() }
        }
        val started = System.nanoTime()
        val body = ErrorBody.read({ }, deadlineMs = 200L, onDeadline = { disconnected.countDown() }) { parked }
        val tookMs = (System.nanoTime() - started) / 1_000_000L

        assertEquals("", body)
        assertTrue("took $tookMs ms", tookMs < 3_000L)
        assertTrue("the connection was disconnected", disconnected.await(3, java.util.concurrent.TimeUnit.SECONDS))
    }

    @Test
    fun `a body that arrives in time is read and the watchdog is cancelled`() {
        var disconnected = false
        val body = ErrorBody.read({ }, deadlineMs = 300L, onDeadline = { disconnected = true }) { ByteArrayInputStream("Bad file (ogg).".toByteArray()) }
        Thread.sleep(500)
        assertEquals("Bad file (ogg).", body)
        assertTrue("no disconnect after a finished read", !disconnected)
    }
}
