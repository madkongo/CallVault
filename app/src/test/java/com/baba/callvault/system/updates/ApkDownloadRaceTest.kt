/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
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
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * BabApps #563: two downloads of one update file raced, pushed the partial past the asset's end, and every resume then got
 * HTTP 416 until the attempts ran out. These tests drive the real [GitHubReleases.downloadApk] against a loopback server
 * that behaves like GitHub's: a Range at or past the end is a 416.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ApkDownloadRaceTest {

    @get:Rule val tmp = TemporaryFolder()

    private val total = 1000
    private val payload = ByteArray(total) { (it % 251).toByte() }
    private lateinit var server: HttpServer
    private lateinit var dest: File

    /** One entry per request: the Range header, or "full" when there was none. */
    private val requests = CopyOnWriteArrayList<String>()
    private val hits = AtomicInteger()
    private var handler: (HttpExchange, Int) -> Unit = { ex, _ -> serve(ex) }
    private val releasables = CopyOnWriteArrayList<CountDownLatch>()

    @Before fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/apk") { ex ->
            try {
                requests += ex.requestHeaders.getFirst("Range") ?: "full"
                handler(ex, hits.getAndIncrement())
            } catch (_: Exception) {
                // the client dropped the connection (a stop): nothing to answer
            } finally {
                runCatching { ex.close() }
            }
        }
        server.start()
        dest = File(tmp.newFolder("updates"), "CallVault-v9.9.9.apk")
    }

    @After fun stop() {
        releasables.forEach { it.countDown() }
        server.stop(0)
        (server.executor as java.util.concurrent.ExecutorService).shutdownNow()
    }

    private val release get() = GitHubReleases.ReleaseInfo("v9.9.9", "http://127.0.0.1:${server.address.port}/apk", total.toLong())

    /** GitHub's rule: a Range from the end onwards is 416; a Range inside is a 206 with the rest; no Range is the whole file. */
    private fun serve(ex: HttpExchange) {
        val range = ex.requestHeaders.getFirst("Range")
        val start = range?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull()
        when {
            start == null -> send(ex, 200, payload)
            start >= total -> ex.sendResponseHeaders(416, -1)
            else -> {
                ex.responseHeaders.add("Content-Range", "bytes $start-${total - 1}/$total")
                send(ex, 206, payload.copyOfRange(start, total))
            }
        }
    }

    private fun send(ex: HttpExchange, code: Int, body: ByteArray) {
        ex.sendResponseHeaders(code, body.size.toLong())
        ex.responseBody.use { it.write(body) }
    }

    /** A body that sends [sent] bytes and then stalls until [hold] opens (a Wi-Fi that went away). */
    private fun stall(ex: HttpExchange, hold: CountDownLatch, started: CountDownLatch, from: Int = 0, sent: Int = 100) {
        ex.sendResponseHeaders(if (from == 0) 200 else 206, (total - from).toLong())
        ex.responseBody.write(payload, from, sent)
        ex.responseBody.flush()
        started.countDown()
        hold.await(30, TimeUnit.SECONDS)
    }

    private fun latch() = CountDownLatch(1).also { releasables += it }

    /** A thread that waits with a timeout (a back-off, or the wait for another download's file slot) shows it as TIMED_WAITING. */
    private fun awaitTimedWait(thread: Thread) = waitUntil("the thread to reach its timed wait") { thread.state == Thread.State.TIMED_WAITING }

    private fun onThread(block: () -> Unit): Thread = Thread(block, "test-download").also { it.isDaemon = true; it.start() }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "timed out waiting for $what" }
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L)
        }
    }

    // --- fault 3: oversize and 416 restart clean --------------------------------------------------------------------

    @Test fun `a partial pushed past the end between attempts is deleted and the next attempt asks for the whole file`() {
        dest.writeBytes(payload.copyOf(400))
        handler = { ex, n ->
            if (n == 0) {
                // the other writer appends while this attempt is on the wire, then the connection dies
                dest.appendBytes(ByteArray(total))
                ex.sendResponseHeaders(500, -1)
            } else serve(ex)
        }

        val ok = GitHubReleases.downloadApk(release, dest, retryDelayMs = 5L)

        assertTrue(ok)
        assertEquals(listOf("bytes=400-", "full"), requests.toList())
        assertArrayEquals(payload, dest.readBytes())
    }

    @Test fun `a 416 on a resume deletes the partial and the same attempt fetches the whole file`() {
        dest.writeBytes(payload.copyOf(400))
        handler = { ex, _ ->
            // a server that calls any Range unsatisfiable (the partial is bad), but serves the whole file
            if (ex.requestHeaders.getFirst("Range") != null) ex.sendResponseHeaders(416, -1) else send(ex, 200, payload)
        }

        val ok = GitHubReleases.downloadApk(release, dest, retryDelayMs = 5L)

        assertTrue(ok)
        assertEquals("the 416 is not retried with the same Range", listOf("bytes=400-", "full"), requests.toList())
        assertArrayEquals("the old partial is not appended to", payload, dest.readBytes())
    }

    private fun resumeAnsweredWith(contentRange: String?) {
        dest.writeBytes(payload.copyOf(400))
        handler = { ex, _ ->
            if (ex.requestHeaders.getFirst("Range") == null) send(ex, 200, payload)
            else {
                if (contentRange != null) ex.responseHeaders.add("Content-Range", contentRange)
                // whatever the header says, the body is the whole file (a server whose answer does not line up with the partial)
                send(ex, 206, payload)
            }
        }
    }

    @Test fun `a 206 that starts somewhere else than the end of the partial restarts from zero`() {
        resumeAnsweredWith("bytes 0-999/1000")

        assertTrue(GitHubReleases.downloadApk(release, dest, retryDelayMs = 5L))

        assertEquals(listOf("bytes=400-", "full"), requests.toList())
        assertArrayEquals(payload, dest.readBytes())
    }

    @Test fun `a 206 for an asset of another size restarts from zero`() {
        resumeAnsweredWith("bytes 400-999/2000")

        assertTrue(GitHubReleases.downloadApk(release, dest, retryDelayMs = 5L))

        assertEquals(listOf("bytes=400-", "full"), requests.toList())
        assertArrayEquals(payload, dest.readBytes())
    }

    @Test fun `a 206 with no Content-Range restarts from zero`() {
        resumeAnsweredWith(null)

        assertTrue(GitHubReleases.downloadApk(release, dest, retryDelayMs = 5L))

        assertEquals(listOf("bytes=400-", "full"), requests.toList())
        assertArrayEquals(payload, dest.readBytes())
    }

    @Test fun `a 206 that continues the partial exactly is appended`() {
        dest.writeBytes(payload.copyOf(400))
        handler = { ex, _ ->
            ex.responseHeaders.add("Content-Range", "bytes 400-999/1000")
            send(ex, 206, payload.copyOfRange(400, total))
        }

        assertTrue(GitHubReleases.downloadApk(release, dest, retryDelayMs = 5L))

        assertEquals(listOf("bytes=400-"), requests.toList())
        assertArrayEquals(payload, dest.readBytes())
    }

    @Test fun `a 200 to a Range request replaces the partial with the whole file`() {
        dest.writeBytes(ByteArray(400) { 7 }) // bytes that are NOT the start of the asset
        handler = { ex, _ -> send(ex, 200, payload) }

        assertTrue(GitHubReleases.downloadApk(release, dest, retryDelayMs = 5L))

        assertEquals(listOf("bytes=400-"), requests.toList())
        assertArrayEquals(payload, dest.readBytes())
    }

    @Test fun `contentRangeMatches accepts only the exact continuation`() {
        assertTrue(GitHubReleases.contentRangeMatches("bytes 400-999/1000", 400, 1000))
        assertFalse(GitHubReleases.contentRangeMatches("bytes 400-999/*", 400, 1000))
        assertFalse(GitHubReleases.contentRangeMatches("bytes 400-899/1000", 400, 1000))
        assertFalse(GitHubReleases.contentRangeMatches("bytes 399-999/1000", 400, 1000))
        assertFalse(GitHubReleases.contentRangeMatches("bytes 400-999/1001", 400, 1000))
        assertFalse(GitHubReleases.contentRangeMatches("garbage", 400, 1000))
        assertFalse(GitHubReleases.contentRangeMatches(null, 400, 1000))
        assertFalse(GitHubReleases.contentRangeMatches("bytes 400-99999999999999999999/1000", 400, 1000))
    }

    @Test fun `a 416 with nothing on disk is a plain failed attempt, not a loop`() {
        handler = { ex, _ -> ex.sendResponseHeaders(416, -1) }

        val ok = GitHubReleases.downloadApk(release, dest, retryDelayMs = 1L)

        assertFalse(ok)
        assertEquals("one request per attempt, six attempts", 6, requests.size)
    }

    @Test fun `a partial that is exactly the asset size is returned for verification without a request`() {
        dest.writeBytes(payload)

        assertTrue(GitHubReleases.downloadApk(release, dest))
        assertEquals(0, requests.size)
    }

    // --- fault 1: stop means stop -----------------------------------------------------------------------------------

    /**
     * A connection like Android's: a blocked read() throws as soon as disconnect() is called (a JDK one makes disconnect wait for the
     * read, so the real wiring is proven here with this fake and the server tests below let the socket die by hand).
     */
    private class BlockingConnection(url: java.net.URL, private val body: ByteArray, private val sentFirst: Int) : java.net.HttpURLConnection(url) {
        val disconnected = CountDownLatch(1)
        val started = CountDownLatch(1)
        private val connected = AtomicBoolean(false)
        override fun connect() {}
        override fun usingProxy() = false
        override fun getResponseCode(): Int { connected.set(true); return 200 }
        override fun getHeaderField(name: String?): String? = null
        // Android: disconnect() on a connection that has not connected yet does nothing.
        override fun disconnect() { if (connected.get()) disconnected.countDown() }
        override fun getInputStream(): java.io.InputStream = object : java.io.InputStream() {
            private var pos = 0
            override fun read() = error("unused")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos < sentFirst) {
                    val n = minOf(len, sentFirst - pos)
                    body.copyInto(b, off, pos, pos + n)
                    pos += n
                    return n
                }
                started.countDown()
                disconnected.await(30, TimeUnit.SECONDS)
                throw java.io.IOException("Socket closed")
            }
        }
    }

    @Test fun `a stop mid-download drops the connection and ends it at once, with no more attempts, no progress after it, and the partial kept`() {
        val opened = CopyOnWriteArrayList<BlockingConnection>()
        val previous = com.baba.callvault.system.net.HttpsOnly.connector
        com.baba.callvault.system.net.HttpsOnly.connector = { url -> BlockingConnection(url, payload, 100).also { opened += it } }
        try {
            val cancel = DownloadCancel()
            val progress = CopyOnWriteArrayList<Int>()
            val result = AtomicBoolean(true)
            val thread = onThread { result.set(GitHubReleases.downloadApk(release, dest, { progress += it }, cancel, retryDelayMs = 5L)) }
            waitUntil("the read to block") { opened.firstOrNull()?.started?.count == 0L }
            val progressAtStop = progress.size

            cancel.cancel()
            thread.join(5_000)

            assertFalse("the blocked read was dropped, so the download ended", thread.isAlive)
            assertFalse(result.get())
            assertEquals("no second attempt", 1, opened.size)
            assertTrue("the connection was disconnected from the stop path", opened[0].disconnected.await(5, TimeUnit.SECONDS))
            assertEquals("the partial is kept for the resume", 100L, dest.length())
            assertEquals("nothing reported after the stop", progressAtStop, progress.size)
        } finally {
            com.baba.callvault.system.net.HttpsOnly.connector = previous
        }
    }

    @Test fun `a stop mid-download against a real socket ends the loop once the socket dies, with no further attempt`() {
        val hold = latch()
        val started = latch()
        handler = { ex, _ -> stall(ex, hold, started) }
        val cancel = DownloadCancel()
        val result = AtomicBoolean(true)
        val thread = onThread { result.set(GitHubReleases.downloadApk(release, dest, cancel = cancel, retryDelayMs = 5L)) }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        waitUntil("the 100 bytes on disk") { dest.length() >= 100L }

        cancel.cancel() // returns at once even though the JDK's disconnect() waits for the blocked read
        hold.countDown() // the stalled socket finally dies (on Android the disconnect itself does this)
        thread.join(5_000)

        assertFalse(thread.isAlive)
        assertFalse(result.get())
        assertEquals("no second attempt after the stop", 1, requests.size)
        assertEquals(100L, dest.length())
    }

    @Test fun `a stop during the back-off ends the loop without sleeping it out or trying again`() {
        handler = { ex, _ -> ex.sendResponseHeaders(500, -1) }
        val cancel = DownloadCancel()
        val result = AtomicBoolean(true)
        val thread = onThread { result.set(GitHubReleases.downloadApk(release, dest, cancel = cancel, retryDelayMs = 60_000L)) }
        waitUntil("the first attempt") { requests.size >= 1 }
        awaitTimedWait(thread) // the attempt has failed and the loop is now inside its 60 s back-off

        cancel.cancel()
        thread.join(5_000)

        assertFalse("did not sleep the 60 s out", thread.isAlive)
        assertFalse(result.get())
        assertEquals(1, requests.size)
    }

    @Test fun `a download started after the stop never opens a connection`() {
        val cancel = DownloadCancel().also { it.cancel() }

        assertFalse(GitHubReleases.downloadApk(release, dest, cancel = cancel))
        assertEquals(0, requests.size)
    }

    // --- fault 2: one writer per file -------------------------------------------------------------------------------

    @Test fun `a second download of the same file waits for the first and then resumes its bytes, never writing beside it`() {
        val hold = latch()
        val started = latch()
        handler = { ex, n -> if (n == 0) stall(ex, hold, started) else serve(ex) }
        val first = DownloadCancel()
        val firstResult = AtomicBoolean(true)
        val secondResult = AtomicBoolean(false)
        val t1 = onThread { firstResult.set(GitHubReleases.downloadApk(release, dest, cancel = first, retryDelayMs = 5L)) }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        waitUntil("the 100 bytes on disk") { dest.length() >= 100L }

        val t2 = onThread { secondResult.set(GitHubReleases.downloadApk(release, dest, retryDelayMs = 5L)) }
        awaitTimedWait(t2) // it is parked on the file's slot
        assertEquals("the second run has not even asked the server", 1, requests.size)
        assertTrue(t2.isAlive)
        assertEquals("and has not touched the file", 100L, dest.length())

        first.cancel() // the system stopped the first run
        hold.countDown() // and its stalled socket dies
        t1.join(5_000)
        t2.join(10_000)

        assertFalse(firstResult.get())
        assertTrue(secondResult.get())
        assertEquals(listOf("full", "bytes=100-"), requests.toList())
        assertArrayEquals("one writer at a time: the bytes are exactly the asset", payload, dest.readBytes())
    }

    @Test fun `a second download that waits too long fails cleanly and writes nothing`() {
        val hold = latch()
        val started = latch()
        handler = { ex, _ -> stall(ex, hold, started) }
        val first = DownloadCancel()
        val t1 = onThread { GitHubReleases.downloadApk(release, dest, cancel = first) }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        waitUntil("the 100 bytes on disk") { dest.length() >= 100L }

        val second = GitHubReleases.downloadApk(release, dest, writerWaitMs = 300L)

        assertFalse(second)
        assertEquals("the second never reached the server", 1, requests.size)
        assertEquals(100L, dest.length())
        first.cancel()
        hold.countDown()
        t1.join(5_000)
    }

    @Test fun `a second download that is itself stopped while it waits ends at once`() {
        val hold = latch()
        val started = latch()
        handler = { ex, _ -> stall(ex, hold, started) }
        val first = DownloadCancel()
        val t1 = onThread { GitHubReleases.downloadApk(release, dest, cancel = first) }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        val secondCancel = DownloadCancel()
        val secondResult = AtomicBoolean(true)
        val t2 = onThread { secondResult.set(GitHubReleases.downloadApk(release, dest, cancel = secondCancel)) }
        awaitTimedWait(t2)

        secondCancel.cancel()
        t2.join(5_000)

        assertFalse("did not wait out the 35 s bound", t2.isAlive)
        assertFalse(secondResult.get())
        assertEquals(1, requests.size)
        first.cancel()
        hold.countDown()
        t1.join(5_000)
    }

    @Test fun `two different files download side by side`() {
        val hold = latch()
        val started = latch()
        handler = { ex, n -> if (n == 0) stall(ex, hold, started) else serve(ex) }
        val other = File(dest.parentFile, "CallVault-v9.9.8.apk")
        val first = DownloadCancel()
        val t1 = onThread { GitHubReleases.downloadApk(release, dest, cancel = first) }
        assertTrue(started.await(10, TimeUnit.SECONDS))

        assertTrue(GitHubReleases.downloadApk(release, other, writerWaitMs = 2_000L))

        first.cancel()
        hold.countDown()
        t1.join(5_000)
    }

    // --- a stop that lands while a connection is being made (round 3) ----------------------------------------------------

    /** A connection that answers [status] at once; [onResponse] runs at the moment the reply is read (a stop can land there). */
    private class ScriptedConnection(
        url: java.net.URL,
        private val status: Int,
        private val body: ByteArray = ByteArray(0),
        private val headers: Map<String, String> = emptyMap(),
        private val onResponse: () -> Unit = {},
    ) : java.net.HttpURLConnection(url) {
        val sent = AtomicBoolean(false)
        override fun connect() {}
        override fun usingProxy() = false
        override fun disconnect() {} // Android: nothing to drop before or after the reply here
        override fun getResponseCode(): Int { sent.set(true); onResponse(); return status }
        override fun getHeaderField(name: String?): String? = headers[name]
        override fun getInputStream(): java.io.InputStream = body.inputStream()
    }

    private fun withConnector(connector: (java.net.URL) -> java.net.HttpURLConnection, block: () -> Unit) {
        val previous = com.baba.callvault.system.net.HttpsOnly.connector
        com.baba.callvault.system.net.HttpsOnly.connector = connector
        try { block() } finally { com.baba.callvault.system.net.HttpsOnly.connector = previous }
    }

    @Test fun `a connection made just after the stop is never sent on`() {
        val cancel = DownloadCancel()
        val made = CopyOnWriteArrayList<ScriptedConnection>()
        withConnector({ url -> cancel.cancel().let { ScriptedConnection(url, 200, payload).also { made += it } } }) {
            assertFalse(GitHubReleases.downloadApk(release, dest, cancel = cancel, retryDelayMs = 5L))
        }

        assertEquals(1, made.size)
        assertFalse("a disconnect before the connect does nothing, so the request must never have gone out", made[0].sent.get())
        assertFalse(dest.exists())
    }

    @Test fun `a 200 that arrives after the stop does not truncate the kept partial`() {
        dest.writeBytes(payload.copyOf(100))
        val cancel = DownloadCancel()
        withConnector({ url -> ScriptedConnection(url, 200, payload, onResponse = { cancel.cancel() }) }) {
            assertFalse(GitHubReleases.downloadApk(release, dest, cancel = cancel, retryDelayMs = 5L))
        }

        assertArrayEquals("the partial is exactly as it was", payload.copyOf(100), dest.readBytes())
    }

    @Test fun `a 416 that arrives after the stop does not delete the kept partial`() {
        dest.writeBytes(payload.copyOf(100))
        val cancel = DownloadCancel()
        withConnector({ url -> ScriptedConnection(url, 416, onResponse = { cancel.cancel() }) }) {
            assertFalse(GitHubReleases.downloadApk(release, dest, cancel = cancel, retryDelayMs = 5L))
        }

        assertEquals(100L, dest.length())
    }

    @Test fun `a mismatched 206 that arrives after the stop does not delete the kept partial`() {
        dest.writeBytes(payload.copyOf(100))
        val cancel = DownloadCancel()
        withConnector({ url -> ScriptedConnection(url, 206, payload, onResponse = { cancel.cancel() }) }) {
            assertFalse(GitHubReleases.downloadApk(release, dest, cancel = cancel, retryDelayMs = 5L))
        }

        assertEquals(100L, dest.length())
    }

    @Test fun `a redirect hop after the stop is never sent`() {
        val cancel = DownloadCancel()
        val made = CopyOnWriteArrayList<ScriptedConnection>()
        withConnector({ url ->
            val hop = made.size
            ScriptedConnection(
                url, if (hop == 0) 302 else 200, payload,
                headers = mapOf("Location" to "http://127.0.0.1:${server.address.port}/other"),
                onResponse = { if (hop == 0) cancel.cancel() },
            ).also { made += it }
        }) {
            assertFalse(GitHubReleases.downloadApk(release, dest, cancel = cancel, retryDelayMs = 5L))
        }

        assertTrue("the second hop was refused before it sent anything", made.drop(1).none { it.sent.get() })
        assertFalse(dest.exists())
    }

    // --- an interrupt is a stop (round 3) ---------------------------------------------------------------------------------

    @Test fun `an interrupt while waiting for the earlier download is a stop, not a writer-wait timeout, and is consumed`() {
        val hold = latch()
        val started = latch()
        handler = { ex, _ -> stall(ex, hold, started) }
        val first = DownloadCancel()
        val t1 = onThread { GitHubReleases.downloadApk(release, dest, cancel = first) }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        val secondCancel = DownloadCancel()
        val events = CopyOnWriteArrayList<DownloadEvent>()
        val secondResult = AtomicBoolean(true)
        val interruptedAfter = AtomicBoolean(true)
        val t2 = onThread {
            secondResult.set(GitHubReleases.downloadApk(release, dest, cancel = secondCancel, onEvent = { e, _, _ -> events += e }))
            interruptedAfter.set(Thread.currentThread().isInterrupted)
        }
        awaitTimedWait(t2)

        t2.interrupt()
        t2.join(5_000)

        assertFalse(t2.isAlive)
        assertFalse(secondResult.get())
        assertTrue("the interrupt stopped the run", secondCancel.isCancelled)
        assertEquals("not reported as a writer-wait timeout", emptyList<DownloadEvent>(), events.toList())
        assertFalse("the interrupt is not left set", interruptedAfter.get())
        first.cancel()
        hold.countDown()
        t1.join(5_000)
    }
}
