/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.After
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * BabApps #563: every recovery and give-up of the update download writes one line to the ALWAYS-ON file (debug logging off),
 * through the real download, the real [UpdateManager.recordDownloadEvent] and the real sink: the event word and the attempt number only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadEventLogTest {

    @get:Rule val tmp = TemporaryFolder()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val shared get() = File(app.filesDir, "usb_debugging_events.txt")
    private val total = 1000
    private val payload = ByteArray(total) { (it % 251).toByte() }
    private lateinit var server: HttpServer
    private lateinit var dest: File
    @Volatile private var hits = 0
    private var handler: (HttpExchange) -> Unit = { hits++; send(it, 200, payload) }
    private val hold = CountDownLatch(1)

    @Before fun start() {
        AlwaysOnWriter.resetForTest()
        shared.delete()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/apk") { ex ->
            try { handler(ex) } catch (_: Exception) { } finally { runCatching { ex.close() } }
        }
        server.start()
        dest = File(tmp.newFolder("updates"), "CallVault-v9.9.9.apk")
    }

    @After fun stop() {
        hold.countDown()
        server.stop(0)
        (server.executor as java.util.concurrent.ExecutorService).shutdownNow()
        AlwaysOnWriter.resetForTest()
        shared.delete()
    }

    private val release get() = GitHubReleases.ReleaseInfo("v9.9.9", "http://127.0.0.1:${server.address.port}/apk", total.toLong())

    private fun send(ex: HttpExchange, code: Int, body: ByteArray) {
        ex.sendResponseHeaders(code, body.size.toLong())
        ex.responseBody.use { it.write(body) }
    }

    private fun download(cancel: DownloadCancel = DownloadCancel(), writerWaitMs: Long = 5_000L) =
        GitHubReleases.downloadApk(
            release, dest, cancel = cancel, retryDelayMs = 1L, writerWaitMs = writerWaitMs,
            onEvent = { event, attempt, cause -> UpdateManager.recordDownloadEvent(app, event, attempt, cause) },
        )

    /** The always-on file's lines with the time prefix taken off. */
    private fun lines(): List<String> {
        AlwaysOnWriter.drainForTest()
        return shared.takeIf { it.exists() }?.readLines().orEmpty().map { it.replace(Regex("""^\S+ \S+@\d+ """), "") }
    }

    private fun assertLine(expected: String) {
        val all = lines()
        assertTrue("expected an always-on line containing \"$expected\" in $all", all.any { it.contains(expected) })
    }

    @Test fun `an oversize partial writes its restart line`() {
        dest.writeBytes(ByteArray(total + 100))

        assertTrue(download())

        assertLine("update download: OVERSIZE_RESTART (attempt 1)")
    }

    @Test fun `an oversize partial that cannot be deleted is not appended to, and the give-up line names it`() {
        val stuck = object : File(dest.path) {
            override fun length() = total + 100L
            override fun delete() = false
        }

        assertFalse(GitHubReleases.downloadApk(
            release, stuck, cancel = DownloadCancel(), retryDelayMs = 1L,
            onEvent = { event, attempt, cause -> UpdateManager.recordDownloadEvent(app, event, attempt, cause) },
        ))

        assertEquals("nothing was requested", 0, hits)
        assertLine("update download: GAVE_UP (attempt")
        assertLine("NOT_DELETED")
    }

    @Test fun `a 416 on a resume writes its restart line`() {
        dest.writeBytes(payload.copyOf(400))
        handler = { ex -> if (ex.requestHeaders.getFirst("Range") != null) ex.sendResponseHeaders(416, -1) else send(ex, 200, payload) }

        assertTrue(download())

        assertLine("update download: RANGE_REFUSED_RESTART (attempt 1)")
    }

    @Test fun `a 206 that does not continue the partial writes its restart line`() {
        dest.writeBytes(payload.copyOf(400))
        handler = { ex ->
            if (ex.requestHeaders.getFirst("Range") == null) send(ex, 200, payload)
            else {
                ex.responseHeaders.add("Content-Range", "bytes 0-999/1000")
                send(ex, 206, payload)
            }
        }

        assertTrue(download())

        assertLine("update download: RANGE_MISMATCH_RESTART (attempt 1)")
    }

    @Test fun `a wait for the earlier download that times out writes its line and writes no bytes`() {
        val started = CountDownLatch(1)
        handler = { ex ->
            ex.sendResponseHeaders(200, total.toLong())
            ex.responseBody.write(payload, 0, 100)
            ex.responseBody.flush()
            started.countDown()
            hold.await(30, TimeUnit.SECONDS)
        }
        val first = DownloadCancel()
        val t = Thread { download(first) }.also { it.isDaemon = true; it.start() }
        assertTrue(started.await(10, TimeUnit.SECONDS))

        assertFalse(download(writerWaitMs = 300L))

        assertLine("update download: WRITER_WAIT_TIMEOUT (attempt 0)")
        first.cancel()
        hold.countDown()
        t.join(5_000)
    }

    @Test fun `running out of attempts writes the give-up line`() {
        handler = { ex -> ex.sendResponseHeaders(500, -1) }

        assertFalse(download())

        assertLine("update download: GAVE_UP (attempt 6, last HTTP 500)")
    }

    @Test fun `a give-up after connection errors names the exception class and nothing else`() {
        handler = { ex -> ex.close() } // the server hangs up without a reply

        assertFalse(download())

        val line = lines().single { it.contains("GAVE_UP") }
        assertTrue("expected the class of the last failure in: $line", Regex("""GAVE_UP \(attempt 6, last error \w*(Exception|Error)\)""").containsMatchIn(line))
        assertFalse("no address in the line: $line", line.contains("127.0.0.1"))
    }

    @Test fun `a give-up after a refused request has no cause to name`() {
        val cancel = DownloadCancel()
        dest.parentFile!!.mkdirs()
        val bad = GitHubReleases.ReleaseInfo("v9.9.9", "ftp://127.0.0.1/apk", total.toLong())

        assertFalse(GitHubReleases.downloadApk(bad, dest, cancel = cancel, retryDelayMs = 1L, onEvent = { e, a, c -> UpdateManager.recordDownloadEvent(app, e, a, c) }))

        assertLine("update download: GAVE_UP (attempt 6, last REFUSED)")
    }

    @Test fun `a give-up after a body that ends short names that as its cause`() {
        handler = { ex -> ex.sendResponseHeaders(200, total.toLong() / 2); ex.responseBody.use { it.write(payload, 0, total / 2) } }

        assertFalse(download())

        assertLine("update download: GAVE_UP (attempt 6, last SHORT_BODY)")
    }

    @Test fun `a download whose network is not allowed never connects and is paused, not failed`() {
        val cancel = DownloadCancel(networkAllowed = { false }, recheckDelayMs = 1L)

        assertFalse(download(cancel))

        assertTrue(cancel.pausedForNetwork)
        assertTrue(cancel.isCancelled)
        assertEquals("nothing was sent", 0, hits)
        assertTrue(dest.length() == 0L)
    }

    @Test fun `a network that stops fitting mid-download ends it within a couple of seconds and no further attempt is made`() {
        var allowed = true
        val cancel = DownloadCancel(networkAllowed = { allowed }, recheckDelayMs = 1L)
        handler = { ex ->
            hits++
            ex.sendResponseHeaders(200, total.toLong())
            for (i in 0 until 10) {
                ex.responseBody.write(payload, i * 100, 100)
                ex.responseBody.flush()
                if (i == 0) allowed = false // Wi-Fi is gone; the phone is on mobile data now
                Thread.sleep(400)
            }
        }
        val result = java.util.concurrent.atomic.AtomicBoolean(true)
        val t = Thread { result.set(download(cancel)) }.also { it.isDaemon = true; it.start() }

        t.join(8_000)

        assertFalse("the download ended before the body was served (10 x 400 ms)", t.isAlive)
        assertFalse(result.get())
        assertTrue(cancel.pausedForNetwork)
        assertEquals("one request, no retry over the other network", 1, hits)
        assertTrue("the partial is kept", dest.length() in 1L until total.toLong())
    }

    @Test fun `the network rule follows the user's choice and unknown never goes ahead`() {
        assertTrue(UpdateDownloadNetwork.WIFI_ONLY.allows(UpdateNetworkRead.UNMETERED))
        assertFalse(UpdateDownloadNetwork.WIFI_ONLY.allows(UpdateNetworkRead.METERED))
        assertFalse(UpdateDownloadNetwork.WIFI_ONLY.allows(UpdateNetworkRead.NONE))
        assertTrue(UpdateDownloadNetwork.ANY.allows(UpdateNetworkRead.METERED))
        assertTrue(UpdateDownloadNetwork.ANY.allows(UpdateNetworkRead.UNMETERED))
        assertTrue("mobile data is allowed: one empty reading in a handover is not a reason to stop", UpdateDownloadNetwork.ANY.allows(UpdateNetworkRead.NONE))
        assertEquals(UpdateDownloadNetwork.WIFI_ONLY, UpdateDownloadNetwork.fromWork("WIFI_ONLY"))
        assertEquals("a job without the key (the 'use mobile data' change) is ANY", UpdateDownloadNetwork.ANY, UpdateDownloadNetwork.fromWork(null))
        assertEquals(UpdateDownloadNetwork.ANY, UpdateDownloadNetwork.fromWork("garbage"))
    }

    @Test fun `a network check that throws counts as not allowed`() {
        val cancel = DownloadCancel(networkAllowed = { error("no connectivity service") }, recheckDelayMs = 1L)

        assertTrue(cancel.stopIfNetworkNotAllowed())
        assertTrue(cancel.pausedForNetwork)
    }

    @Test fun `a clean download writes no download line`() {
        assertTrue(download())

        assertEquals(emptyList<String>(), lines().filter { it.contains("update download:") })
    }
}
