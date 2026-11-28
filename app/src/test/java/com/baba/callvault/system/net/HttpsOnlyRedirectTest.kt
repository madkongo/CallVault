/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.net

import com.baba.callvault.system.net.HttpsOnly.RefusalCause
import com.baba.callvault.system.net.HttpsOnly.Redirect
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URL

/**
 * W3-G13 §2.5, §16.6 and §17.5: the hand-followed redirects. The rules as a pure function first (every row, https
 * included), then through [HttpsOnly.open] against two real loopback servers (two ports = two origins).
 */
class HttpsOnlyRedirectTest {

    private fun u(s: String) = URL(s)
    private val all = mapOf(
        "Authorization" to "Bearer k", "api-key" to "k", "Range" to "bytes=10-", "If-Range" to "x",
        "Content-Type" to "audio/wav", "Accept" to "application/json", "User-Agent" to "cv", "Cookie" to "s=1",
    )

    @Test
    fun `https to http is refused on any hop`() {
        assertEquals(Redirect.Step.Refuse(RefusalCause.HTTPS_TO_HTTP), Redirect.next(u("https://a.example/x"), u("http://a.example/x"), 302, false, all, 0))
        assertEquals(Redirect.Step.Refuse(RefusalCause.HTTPS_TO_HTTP), Redirect.next(u("https://pub.example/x"), u("http://192.168.1.5/x"), 307, true, all, 0))
    }

    @Test
    fun `more than five hops is refused`() {
        assertEquals(Redirect.Step.Refuse(RefusalCause.TOO_MANY_HOPS), Redirect.next(u("https://a.example/1"), u("https://a.example/2"), 302, false, all, HttpsOnly.MAX_HOPS))
        assertTrue(Redirect.next(u("https://a.example/1"), u("https://a.example/2"), 302, false, all, HttpsOnly.MAX_HOPS - 1) is Redirect.Step.Follow)
    }

    @Test
    fun `a POST 307 or 308 to another origin is refused, nothing sent`() {
        assertEquals(Redirect.Step.Refuse(RefusalCause.POST_TO_OTHER_ORIGIN), Redirect.next(u("https://a.example/v1"), u("https://b.example/v1"), 307, true, all, 0))
        assertEquals(Redirect.Step.Refuse(RefusalCause.POST_TO_OTHER_ORIGIN), Redirect.next(u("https://a.example/v1"), u("https://a.example:8443/v1"), 308, true, all, 0))
    }

    @Test
    fun `a POST 307 to the same origin re-sends the body with every header`() {
        assertEquals(Redirect.Step.Follow(all, keepBody = true), Redirect.next(u("https://a.example/v1"), u("https://a.example/v2"), 307, true, all, 0))
    }

    @Test
    fun `a POST 302 follows as a GET without body or content headers`() {
        val step = Redirect.next(u("https://a.example/v1"), u("https://a.example/v2"), 302, true, all, 0) as Redirect.Step.Follow
        assertFalse(step.keepBody)
        assertNull(step.headers["Content-Type"])
        assertEquals("Bearer k", step.headers["Authorization"])
    }

    @Test
    fun `a GET keeps its Range and If-Range on the same host and at a CDN`() {
        val same = Redirect.next(u("https://a.example/f"), u("https://a.example/g"), 302, false, mapOf("Range" to "bytes=5-"), 0) as Redirect.Step.Follow
        assertEquals("bytes=5-", same.headers["Range"])
        val cdn = Redirect.next(u("https://a.example/f"), u("https://cdn.example/g"), 302, false, all, 0) as Redirect.Step.Follow
        assertEquals(
            mapOf("Range" to "bytes=10-", "If-Range" to "x", "Accept" to "application/json", "User-Agent" to "cv"),
            cdn.headers,
        )
    }

    @Test
    fun `a GET at a CDN loses the key, the api key and the cookie`() {
        val cdn = Redirect.next(u("https://a.example/f"), u("https://cdn.example/g"), 302, false, all, 0) as Redirect.Step.Follow
        listOf("Authorization", "api-key", "Cookie", "Content-Type").forEach { assertNull(it, cdn.headers[it]) }
    }

    @Test
    fun `on another origin only Accept and User-Agent travel on`() {
        val step = Redirect.next(u("https://a.example/f"), u("https://b.example/g"), 302, true, all, 0) as Redirect.Step.Follow
        assertEquals(mapOf("Accept" to "application/json", "User-Agent" to "cv"), step.headers)
    }

    @Test
    fun `the built-in policy takes a bracketed IPv6 loopback, and localhost only when it resolves to loopback`() {
        val before = HttpsOnly.loopbackResolver
        try {
            assertEquals(HttpsOnly.Check.Allowed, HttpsOnly.HTTPS.check(u("http://[::1]:8080/x")))
            HttpsOnly.loopbackResolver = CleartextHost.Resolver { null }
            assertEquals(HttpsOnly.Check.Refused(RefusalCause.NOT_ALLOWED), HttpsOnly.HTTPS.check(u("http://localhost:8080/x")))
            HttpsOnly.loopbackResolver = CleartextHost.Resolver { listOf(byteArrayOf(192.toByte(), 168.toByte(), 1, 5)) }
            assertEquals(HttpsOnly.Check.Refused(RefusalCause.NOT_ALLOWED), HttpsOnly.HTTPS.check(u("http://localhost:8080/x")))
            HttpsOnly.loopbackResolver = CleartextHost.Resolver { listOf(byteArrayOf(127, 0, 0, 1)) }
            assertEquals(HttpsOnly.Check.Allowed, HttpsOnly.HTTPS.check(u("http://localhost:8080/x")))
            assertEquals(HttpsOnly.Check.Refused(RefusalCause.NOT_ALLOWED), HttpsOnly.HTTPS.check(u("http://nas.example.org/x")))
        } finally {
            HttpsOnly.loopbackResolver = before
        }
    }

    // ---- Through HttpsOnly.open, against real loopback servers ----

    private lateinit var a: HttpServer
    private lateinit var b: HttpServer
    private val seen = mutableListOf<String>()
    private val refusals = mutableListOf<RefusalCause>()

    private fun HttpServer.route(path: String, handler: (HttpExchange) -> Unit) = createContext(path) { ex ->
        synchronized(seen) { seen += "${address.port}${ex.requestURI.path} ${ex.requestMethod} body=${ex.requestBody.readBytes().size} range=${ex.requestHeaders.getFirst("Range")} key=${ex.requestHeaders.getFirst("Authorization")}" }
        handler(ex)
        ex.close()
    }

    private fun redirect(ex: HttpExchange, code: Int, to: String) {
        ex.responseHeaders.add("Location", to)
        ex.sendResponseHeaders(code, -1)
    }

    private fun ok(ex: HttpExchange) = ex.sendResponseHeaders(200, -1)

    @Before
    fun start() {
        HttpsOnly.refusalLog = HttpsOnly.RefusalLog { synchronized(refusals) { refusals += it } }
        a = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        b = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        a.route("/post302") { redirect(it, 302, "/target") }
        a.route("/post307") { redirect(it, 307, "/target") }
        a.route("/cross307") { redirect(it, 307, "http://127.0.0.1:${b.address.port}/target") }
        a.route("/cdn") { redirect(it, 302, "http://127.0.0.1:${b.address.port}/file") }
        a.route("/loop") { redirect(it, 302, "/loop") }
        a.route("/target") { ok(it) }
        b.route("/target") { ok(it) }
        b.route("/file") { ex ->
            // Like a CDN that honours a byte range: 206 with the rest of a 1000-byte file.
            val range = ex.requestHeaders.getFirst("Range")
            if (range == null) {
                ok(ex)
            } else {
                val from = range.removePrefix("bytes=").removeSuffix("-").toLong()
                ex.responseHeaders.add("Content-Range", "bytes $from-999/1000")
                ex.sendResponseHeaders(206, -1)
            }
        }
        a.start()
        b.start()
    }

    @After
    fun stop() {
        a.stop(0)
        b.stop(0)
        HttpsOnly.refusalLog = HttpsOnly.RefusalLog { }
    }

    private fun base(s: HttpServer) = "http://127.0.0.1:${s.address.port}"

    private fun post(path: String) = HttpsOnly.open(
        HttpsOnly.Request(base(a) + path, mapOf("Authorization" to "Bearer k", "Content-Type" to "audio/wav"), ByteArray(7), 5_000, 5_000),
        HttpsOnly.HTTPS,
    )

    @Test
    fun `a POST answered 302 reaches the target as a GET with no body`() {
        val r = post("/post302") as HttpsOnly.Result.Opened
        r.connection.disconnect()

        assertEquals(200, r.status)
        assertEquals("${a.address.port}/target GET body=0 range=null key=Bearer k", seen.last())
    }

    @Test
    fun `a POST answered 307 on the same origin re-sends its body`() {
        val r = post("/post307") as HttpsOnly.Result.Opened
        r.connection.disconnect()

        assertEquals("${a.address.port}/target POST body=7 range=null key=Bearer k", seen.last())
    }

    @Test
    fun `a POST answered 307 to another origin is refused and nothing reaches it`() {
        val r = post("/cross307")

        assertEquals(HttpsOnly.Result.Refused(RefusalCause.POST_TO_OTHER_ORIGIN), r)
        assertTrue(seen.none { it.startsWith("${b.address.port}") })
        assertEquals(listOf(RefusalCause.POST_TO_OTHER_ORIGIN), refusals)
    }

    @Test
    fun `a ranged GET answered 302 to another origin resumes there with a 206, without its key`() {
        val r = HttpsOnly.open(
            HttpsOnly.Request(base(a) + "/cdn", mapOf("Range" to "bytes=100-", "Authorization" to "Bearer k"), null, 5_000, 5_000),
            HttpsOnly.HTTPS,
        ) as HttpsOnly.Result.Opened
        val contentRange = r.connection.getHeaderField("Content-Range")
        r.connection.disconnect()

        assertEquals(206, r.status)
        assertEquals("bytes 100-999/1000", contentRange)
        assertEquals("${b.address.port}/file GET body=0 range=bytes=100- key=null", seen.last())
    }

    @Test
    fun `a redirect loop stops after five hops`() {
        val r = HttpsOnly.open(HttpsOnly.Request(base(a) + "/loop", emptyMap(), null, 5_000, 5_000), HttpsOnly.HTTPS)

        assertEquals(HttpsOnly.Result.Refused(RefusalCause.TOO_MANY_HOPS), r)
        assertEquals(HttpsOnly.MAX_HOPS + 1, seen.size)
    }

    @Test
    fun `plain http to anything but loopback is refused by the built-in policy before connecting`() {
        val r = HttpsOnly.open(HttpsOnly.Request("http://192.0.2.1:9/x", emptyMap(), null, 5_000, 5_000), HttpsOnly.HTTPS)

        assertEquals(HttpsOnly.Result.Refused(RefusalCause.NOT_ALLOWED), r)
    }
}
