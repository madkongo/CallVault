/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import com.baba.callvault.system.net.CleartextConsent
import com.baba.callvault.system.net.CleartextHost
import com.baba.callvault.system.net.HttpsOnly
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetSocketAddress

/**
 * W3-G13 §2.5, §16.5, §17.3, §17.5 through the real client and poster: a custom http host without the user's OK is refused
 * before anything is sent, with its own cause (not the invalid-URL text) that is not retried; loopback is sent to; a call's
 * audio redirected to another origin is not sent there.
 */
@RunWith(RobolectricTestRunner::class) // for a real org.json
@Config(sdk = [35])
class CustomHostConsentTest {

    private class NoOkStore : CleartextConsent.Store {
        override fun consentOrigin(): String? = null
        override fun consentNetworks(): Map<String, Boolean> = emptyMap()
        override fun grant(origin: String, networkKey: String, wasPrivate: Boolean) = Unit
    }

    private lateinit var a: HttpServer
    private lateinit var b: HttpServer
    private var bHits = 0
    private val segments = """{"text":"hi","segments":[{"start":0.0,"end":1.0,"text":"hi"}]}"""

    @Before
    fun start() {
        a = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        b = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        a.createContext("/ok/v1/audio/transcriptions") { ex ->
            ex.requestBody.readBytes()
            val bytes = segments.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        a.createContext("/moved/v1/audio/transcriptions") { ex ->
            ex.requestBody.readBytes()
            ex.responseHeaders.add("Location", "http://127.0.0.1:${b.address.port}/v1/audio/transcriptions")
            ex.sendResponseHeaders(307, -1)
            ex.close()
        }
        b.createContext("/") { ex -> bHits++; ex.sendResponseHeaders(200, -1); ex.close() }
        a.start()
        b.start()
    }

    @After
    fun stop() {
        a.stop(0)
        b.stop(0)
    }

    private fun client(base: String) = CloudTranscriptionClient(
        UrlConnectionPoster(policy = CleartextConsent.CustomServerPolicy(base, NoOkStore(), CleartextHost.Resolver { null }, { "wifi:home" })),
    )

    private fun endpoint(base: String) = CloudEndpoint(TranscriptionService.CUSTOM, "Custom", base, "whisper-1")

    @Test
    fun `a private http host without the user's OK is refused before sending, with its own cause`() {
        val base = "http://10.0.2.2:9/v1"
        try {
            client(base).transcribe(endpoint(base), "sk-key", ByteArray(10), null)
            fail("must not send")
        } catch (e: CloudError) {
            assertEquals(CloudError.Kind.NOT_SET_UP, e.kind)
            // A code, not words (general r1 M1): the row and the notice name the place; no host reaches the row or a log.
            assertTrue(e.isHttpOkNeeded)
            assertEquals(CloudError.HTTP_OK_NEEDED, e.message)
            assertTrue(!e.isRetryable)
        }
    }

    @Test
    fun `loopback http is sent to without a question`() {
        val base = "http://127.0.0.1:${a.address.port}/ok/v1"

        val result = client(base).transcribe(endpoint(base), "sk-key", ByteArray(10), null)

        assertEquals(1, result.size)
    }

    @Test
    fun `audio redirected to another origin is not sent there`() {
        val base = "http://127.0.0.1:${a.address.port}/moved/v1"
        try {
            client(base).transcribe(endpoint(base), "sk-key", ByteArray(10), null)
            fail("must not follow")
        } catch (e: CloudError) {
            assertEquals(CloudError.Kind.REJECTED, e.kind)
            assertEquals(RefusalWords.ENGLISH.text(HttpsOnly.RefusalCause.POST_TO_OTHER_ORIGIN, "Custom"), e.message)
        }
        assertEquals(0, bHits)
    }
}
