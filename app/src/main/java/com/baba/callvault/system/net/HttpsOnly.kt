/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.net

import java.io.IOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URL

/**
 * The only way this app opens an HTTP connection (W3-G13 §2.5, §16.6, §17.5; N2-151). HttpsOnlyGuardTest keeps every
 * `openConnection(` in this file.
 *
 * Why it exists: the manifest keeps `usesCleartextTraffic="true"` (#67, a user's own Whisper server on a LAN or VPN), and
 * Network Security Config cannot allow a host known only at run time. That flag opens cleartext to the WHOLE process (WebView,
 * Google libraries included); this file narrows it for our own requests: each request names a [Policy], and every hop of it
 * is checked by that policy before anything is sent.
 *
 * Redirects are never followed by the platform (`instanceFollowRedirects = false`). They are followed here, at most
 * [MAX_HOPS] hops; each `Location` is resolved against the current URL and checked again:
 * - https to http is refused on every hop ([RefusalCause.HTTPS_TO_HTTP]);
 * - GET follows as GET; a POST answered 301/302/303 follows as a GET with no body (as HttpURLConnection does);
 *   a POST answered 307/308 re-sends the same body to the SAME origin only, and is refused to another origin
 *   ([RefusalCause.POST_TO_OTHER_ORIGIN]): call audio is never sent to an address the user did not set;
 * - on a changed origin (scheme, host or port) only `Accept` and `User-Agent` travel on, plus `Range` and `If-Range` on a
 *   GET; `Authorization`, any key header, cookies and every `Content-*` header are dropped. `Range` and `If-Range` are not
 *   credentials, and every download (the models from huggingface.co, the APK from github.com) is redirected to a CDN on
 *   another origin: without them a resume would get a 200, and the model download gives up after two of those (general r1
 *   H1; the W3-G13 §17.5 amendment, round 2).
 *
 * A refused request sends nothing to the refused address. It is told on the always-on log through [refusalLog] (its cause
 * word only: no host, no URL).
 */
object HttpsOnly {

    /** At most this many redirects per request. */
    const val MAX_HOPS = 5

    /** Why a request was not sent (or not followed). The enum name is the cause word of the always-on line. */
    enum class RefusalCause { NOT_ALLOWED, NEEDS_CONSENT, HTTPS_TO_HTTP, TOO_MANY_HOPS, POST_TO_OTHER_ORIGIN }

    /** What a [Policy] says about one address. */
    sealed interface Check {
        data object Allowed : Check
        data class Refused(val cause: RefusalCause) : Check
    }

    /**
     * Whether [url] may be opened. May throw [IOException] when it cannot tell yet (a host name that did not resolve): the
     * request then fails as a network error, never as a refusal and never as a send.
     */
    fun interface Policy {
        @Throws(IOException::class)
        fun check(url: URL): Check
    }

    /**
     * The built-in services, the update check and the model catalogue: https only, or http to this phone's loopback: a
     * loopback literal (`127.0.0.1`, `[::1]`; `URL.host` keeps the brackets, security r1 LOW-4), or `localhost` when
     * [loopbackResolver] says it is loopback and nothing else. Any other name is refused without a lookup.
     */
    val HTTPS: Policy = Policy { url ->
        when {
            url.protocol.equals("https", ignoreCase = true) -> Check.Allowed
            url.protocol.equals("http", ignoreCase = true) && isLoopback(url.host.orEmpty()) -> Check.Allowed
            else -> Check.Refused(RefusalCause.NOT_ALLOWED)
        }
    }

    private fun isLoopback(host: String): Boolean {
        val h = CleartextHost.bare(host)
        val literal = CleartextHost.literal(h)
        if (literal != null) return literal == CleartextHost.HostClass.LOOPBACK
        return h == "localhost" && CleartextHost.classify(h, loopbackResolver) == CleartextHost.HostClass.LOOPBACK
    }

    /**
     * How `localhost` is resolved for [HTTPS]: the bounded platform lookup, set at app start ([HttpsRefusalLog.install]).
     * Until then (and in JVM tests that set none) nothing resolves, so `localhost` is refused: fail closed.
     */
    @Volatile
    var loopbackResolver: CleartextHost.Resolver = CleartextHost.Resolver { null }

    /** Where a refusal is told (always-on). Set once at app start; a no-op until then (and in JVM tests). */
    fun interface RefusalLog {
        fun refused(cause: RefusalCause)
    }

    @Volatile
    var refusalLog: RefusalLog = RefusalLog { }

    /** One request: GET when [body] is null, else POST with [body] (a byte array, so a 307/308 can re-send it as is). */
    class Request(
        val url: String,
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray? = null,
        val connectTimeoutMs: Int,
        val readTimeoutMs: Int,
    )

    sealed interface Result {
        /** The final reply's connection, its status already read. The caller reads it and must [HttpURLConnection.disconnect]. */
        class Opened(val connection: HttpURLConnection, val status: Int) : Result

        /** Nothing was sent to the refused address; [cause] says why. */
        data class Refused(val cause: RefusalCause) : Result
    }

    /** Opens a connection to [url]. Every connection the app makes is created here (HttpsOnlyGuardTest). */
    internal var connector: (URL) -> HttpURLConnection = { url -> url.openConnection() as HttpURLConnection }

    /**
     * Sends [request] under [policy], following redirects by hand. [onConnection] sees every connection as it is made, so
     * a caller can drop it when its work is cancelled.
     *
     * @throws IOException on a network failure, as HttpURLConnection would.
     */
    @Throws(IOException::class)
    fun open(request: Request, policy: Policy, onConnection: (HttpURLConnection) -> Unit = {}): Result {
        var url = try { URL(request.url) } catch (e: MalformedURLException) { return refused(RefusalCause.NOT_ALLOWED) }
        var post = request.body != null
        var body = request.body
        var headers = request.headers
        var hops = 0
        while (true) {
            val check = policy.check(url)
            if (check is Check.Refused) return refused(check.cause)
            val connection = connector(url)
            try {
                onConnection(connection)
            } catch (e: Exception) {
                connection.disconnect()
                throw e
            }
            val status = try {
                send(connection, request, headers, post, body)
            } catch (e: Exception) {
                connection.disconnect()
                throw e
            }
            if (status !in REDIRECTS) return Result.Opened(connection, status)
            val location = connection.getHeaderField("Location")
            if (location.isNullOrBlank()) return Result.Opened(connection, status)
            connection.disconnect()
            val next = try { URL(url, location) } catch (e: MalformedURLException) { return refused(RefusalCause.NOT_ALLOWED) }
            val step = Redirect.next(url, next, status, post, headers, hops)
            if (step is Redirect.Step.Refuse) return refused(step.cause)
            step as Redirect.Step.Follow
            if (!step.keepBody) { post = false; body = null }
            headers = step.headers
            url = next
            hops++
        }
    }

    private fun refused(cause: RefusalCause): Result.Refused {
        runCatching { refusalLog.refused(cause) }
        return Result.Refused(cause)
    }

    private fun send(connection: HttpURLConnection, request: Request, headers: Map<String, String>, post: Boolean, body: ByteArray?): Int {
        connection.instanceFollowRedirects = false
        connection.connectTimeout = request.connectTimeoutMs
        connection.readTimeout = request.readTimeoutMs
        connection.useCaches = false
        headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        if (post && body != null) {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
        }
        return connection.responseCode
    }

    /** The redirect rules as a pure function (W3-G13 §16.6, §17.5), so every row is testable without a server. */
    object Redirect {
        sealed interface Step {
            data class Follow(val headers: Map<String, String>, val keepBody: Boolean) : Step
            data class Refuse(val cause: RefusalCause) : Step
        }

        /** Headers that travel to another origin; everything else is dropped there. */
        private val CROSS_ORIGIN_HEADERS = setOf("accept", "user-agent")

        /** A GET also keeps its byte range on another origin (§17.5 amendment): a resume through a CDN stays a resume. */
        private val CROSS_ORIGIN_GET_HEADERS = CROSS_ORIGIN_HEADERS + setOf("range", "if-range")

        fun next(from: URL, to: URL, status: Int, post: Boolean, headers: Map<String, String>, hopsSoFar: Int): Step {
            if (hopsSoFar >= MAX_HOPS) return Step.Refuse(RefusalCause.TOO_MANY_HOPS)
            if (from.protocol.equals("https", true) && !to.protocol.equals("https", true)) return Step.Refuse(RefusalCause.HTTPS_TO_HTTP)
            val sameOrigin = sameOrigin(from, to)
            val keepsMethod = status == TEMPORARY_REDIRECT || status == PERMANENT_REDIRECT
            if (post && keepsMethod && !sameOrigin) return Step.Refuse(RefusalCause.POST_TO_OTHER_ORIGIN)
            val keepBody = post && keepsMethod
            val travels = if (post) CROSS_ORIGIN_HEADERS else CROSS_ORIGIN_GET_HEADERS
            var next = if (sameOrigin) headers else headers.filterKeys { it.lowercase() in travels }
            if (post && !keepBody) next = next.filterKeys { !it.lowercase().startsWith("content-") }
            return Step.Follow(next, keepBody)
        }

        fun sameOrigin(a: URL, b: URL): Boolean =
            a.protocol.equals(b.protocol, true) && a.host.equals(b.host, true) && portOf(a) == portOf(b)

        private fun portOf(u: URL): Int = if (u.port >= 0) u.port else u.defaultPort
    }

    private const val TEMPORARY_REDIRECT = 307
    private const val PERMANENT_REDIRECT = 308
    private val REDIRECTS = setOf(301, 302, 303, TEMPORARY_REDIRECT, PERMANENT_REDIRECT)
}
