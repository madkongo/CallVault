/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import android.content.Context
import com.baba.callvault.R
import com.baba.callvault.server.DebugFaults
import com.baba.callvault.system.net.CustomServerNet
import com.baba.callvault.system.net.HttpsOnly
import com.baba.callvault.transcription.TranscriptSegment
import com.baba.callvault.utils.AppLogger
import java.io.IOException

/**
 * The answer to one POST: its status and, when it succeeded, its body. For a refusal (non-2xx), [errorBody] holds at most
 * [ErrorBody.MAX_BYTES] of the refusal's own text, for format and timing refusals; it is never logged or stored.
 */
data class HttpReply(
    val status: Int,
    val body: String,
    val retryAfter: String? = null,
    val errorBody: String = "",
    /** Set when nothing was sent to the address (W3-G13 §2.5): https-only, a missing http OK, or a refused redirect. */
    val refusal: HttpsOnly.RefusalCause? = null,
) {
    /** Sizes only: a reply printed by mistake must not carry words or the refusal's text into a log. */
    override fun toString(): String = "HttpReply(status $status, body ${body.length} chars, error body ${errorBody.length} chars, refusal $refusal)"

    companion object {
        /** The reply for a request [HttpsOnly] did not send. */
        fun refused(cause: HttpsOnly.RefusalCause) = HttpReply(status = 0, body = "", refusal = cause)
    }
}

/**
 * The words for a request that was not sent (W3-G13 §16.5, §17.3), on the recording and in its log line. The app passes its
 * translated strings; [ENGLISH] is the fallback (JVM tests, the settings Test). They name the service by its label, never the
 * host: the cause lands in the recording's row and its log lines (checklist Q12).
 */
fun interface RefusalWords {
    fun text(cause: HttpsOnly.RefusalCause, service: String): String

    companion object {
        val ENGLISH = RefusalWords { cause, service ->
            when (cause) {
                HttpsOnly.RefusalCause.NEEDS_CONSENT ->
                    "Waiting for your OK to send to $service without encryption. Open Settings, Where to transcribe."
                HttpsOnly.RefusalCause.POST_TO_OTHER_ORIGIN ->
                    "The transcription server redirected the call to another address, so CallVault did not send it."
                HttpsOnly.RefusalCause.HTTPS_TO_HTTP, HttpsOnly.RefusalCause.TOO_MANY_HOPS ->
                    "The server tried to move the transfer to an unencrypted or looping address, so CallVault stopped."
                HttpsOnly.RefusalCause.NOT_ALLOWED -> "$service's address cannot be used. Check it in Settings, Where to transcribe."
            }
        }
    }
}

/** One HTTPS POST. Substituted in tests, which must never reach a real service. */
fun interface HttpPoster {
    /** @throws IOException when the server could not be reached or the connection broke. */
    fun post(url: String, headers: Map<String, String>, body: ByteArray): HttpReply
}

/**
 * Sends one chunk of WAV to an OpenAI-compatible `/audio/transcriptions` and returns its segments.
 *
 * The key travels in the Authorization header and nowhere else: not in a URL, not in a message, not in
 * a log line. The contact-name prompt the on-device path uses is deliberately NOT sent — a name is
 * more than the service needs to hear.
 */
class CloudTranscriptionClient(private val http: HttpPoster = UrlConnectionPoster()) {

    /** How a request that was not sent is worded (W3-G13 §17.3). A second constructor, so `CloudTranscriptionClient { … }` stays the poster. */
    private var words: RefusalWords = RefusalWords.ENGLISH

    constructor(http: HttpPoster, words: RefusalWords) : this(http) {
        this.words = words
    }


    /** The multipart fields for one request; split out so the request shape is testable. */
    internal fun fields(
        endpoint: CloudEndpoint,
        language: String?,
        includeWords: Boolean = endpoint.service == TranscriptionService.GROQ,
    ): List<Pair<String, String>> = buildList {
        add("model" to endpoint.model)
        add("response_format" to "verbose_json")
        if (includeWords) add("timestamp_granularities[]" to "word")
        add("timestamp_granularities[]" to "segment")
        add("temperature" to "0")
        isoLanguage(language)?.let { add("language" to it) }
    }

    /** @throws CloudError for every way this can fail. */
    fun transcribe(endpoint: CloudEndpoint, apiKey: String, wav: ByteArray, language: String?): List<TranscriptSegment> =
        transcribe(endpoint, apiKey, wav, WAV, language)

    /** As above, for audio in another container — the recording's own bytes, see [UploadFormat]. */
    fun transcribe(
        endpoint: CloudEndpoint,
        apiKey: String,
        audio: ByteArray,
        format: UploadFormat.Named,
        language: String?,
    ): List<TranscriptSegment> {
        val body = send(endpoint, apiKey, audio, format, language)
        return VerboseJsonParser.segments(body, endpoint.label)
    }

    /** What the Settings "Test" button reports. */
    enum class TestOutcome { WORKS, BAD_KEY, NO_TIMINGS, UNREACHABLE, REFUSED }

    /** One second of silence: proves the key, the address and the model, and that timings come back. */
    fun test(endpoint: CloudEndpoint, apiKey: String): TestOutcome {
        val body = try {
            send(endpoint, apiKey, WavEncoder.silence(), WAV, language = null)
        } catch (e: CloudError) {
            return when (e.kind) {
                CloudError.Kind.BAD_KEY -> TestOutcome.BAD_KEY
                CloudError.Kind.RETRY_LATER -> TestOutcome.UNREACHABLE
                else -> TestOutcome.REFUSED
            }
        }
        val result = runCatching { VerboseJsonParser.read(body) }.getOrNull() ?: return TestOutcome.REFUSED
        return if (result.hasSegmentsField) TestOutcome.WORKS else TestOutcome.NO_TIMINGS
    }

    private fun send(
        endpoint: CloudEndpoint,
        apiKey: String,
        audio: ByteArray,
        format: UploadFormat.Named,
        language: String?,
    ): String {
        if (apiKey.isBlank()) throw CloudError.notSetUp(endpoint.label)
        // A header value must be printable ASCII; anything else makes HttpURLConnection throw an
        // exception whose message can quote the header — the key. Refused here with our own words.
        if (!isPlausibleKey(apiKey.trim())) {
            throw CloudError(CloudError.Kind.BAD_KEY, "The ${endpoint.label} key has characters a key cannot contain. Paste it again.")
        }
        val includeWords = endpoint.service == TranscriptionService.GROQ
        val first = post(endpoint, apiKey, audio, format, language, includeWords)
        val reply = if (includeWords && first.status == HTTP_BAD_REQUEST &&
            first.errorBody.contains("granularit", ignoreCase = true)
        ) {
            AppLogger.w("CV:CloudTranscribe", "Groq refused timestamp granularities (400), retrying with segments only")
            post(endpoint, apiKey, audio, format, language, includeWords = false)
        } else first
        reply.refusal?.let { cause ->
            // Nothing was sent there. A missing http OK waits for the user (not retried; the OK re-queues it, HttpOkRequeue);
            // a refused address or redirect cannot be fixed by waiting.
            if (cause == HttpsOnly.RefusalCause.NEEDS_CONSENT) throw CloudError.httpOkNeeded()
            throw CloudError(CloudError.Kind.REJECTED, words.text(cause, endpoint.label))
        }
        if (reply.status !in HTTP_OK_RANGE) {
            throw CloudError.forHttpStatus(reply.status, endpoint.label, refusalBody(reply))
                .withRetryAfter(PassRetry.parseRetryAfter(reply.retryAfter))
        }
        return reply.body
    }

    private fun post(
        endpoint: CloudEndpoint,
        apiKey: String,
        audio: ByteArray,
        format: UploadFormat.Named,
        language: String?,
        includeWords: Boolean,
    ): HttpReply {
        val form = MultipartForm()
        val payload = try {
            form.build(fields(endpoint, language, includeWords), "file", format.fileName, format.contentType, audio)
        } catch (e: IllegalArgumentException) {
            // A Custom model name with a quote or a line break in it: refused, never sent.
            throw CloudError(CloudError.Kind.REJECTED, "The model name for ${endpoint.label} has a character it cannot contain.")
        }
        return try {
            http.post(
                endpoint.transcriptionsUrl,
                mapOf(
                    "Authorization" to "Bearer ${apiKey.trim()}",
                    "Content-Type" to form.contentType,
                    "Accept" to "application/json",
                ),
                payload,
            )
        } catch (e: IOException) {
            throw CloudError.network(endpoint.label, e)
        }
    }

    /** The refusal's body for the classifier; in a debug build, `cloud_400_body=<text>` stands in for a 400's (run E7). */
    private fun refusalBody(reply: HttpReply): String {
        if (reply.status != HTTP_BAD_REQUEST) return reply.errorBody
        return DebugFaults.current().text(DebugFaults.Fault.CLOUD_400_BODY) ?: reply.errorBody
    }

    companion object {
        /**
         * The client for [endpoint] as set on this phone: the custom server gets its http rule (W3-G13 §2.5, §17.6), every
         * built-in service https only; refusals are told in the app's own words.
         */
        fun forEndpoint(context: Context, endpoint: CloudEndpoint, pinnedHttpOrigin: String? = null, oneRunName: String? = null): CloudTranscriptionClient {
            val app = context.applicationContext
            val policy = if (endpoint.service == TranscriptionService.CUSTOM) {
                CustomServerNet.policy(app, endpoint.baseUrl, pinnedHttpOrigin, oneRunName)
            } else {
                HttpsOnly.HTTPS
            }
            return CloudTranscriptionClient(UrlConnectionPoster(policy = policy), appWords(app))
        }

        /** [RefusalWords] from the app's strings (strings_g13a.xml). */
        fun appWords(context: Context): RefusalWords = RefusalWords { cause, service ->
            when (cause) {
                HttpsOnly.RefusalCause.NEEDS_CONSENT -> context.getString(R.string.g13a_http_consent_cause, service)
                HttpsOnly.RefusalCause.POST_TO_OTHER_ORIGIN -> context.getString(R.string.g13a_redirect_other_address)
                HttpsOnly.RefusalCause.HTTPS_TO_HTTP, HttpsOnly.RefusalCause.TOO_MANY_HOPS ->
                    context.getString(R.string.g13a_redirect_unencrypted_or_looping)
                HttpsOnly.RefusalCause.NOT_ALLOWED -> RefusalWords.ENGLISH.text(cause, service)
            }
        }

        private const val HTTP_BAD_REQUEST = 400
        private val WAV = UploadFormat.Named("chunk.wav", "audio/wav")
        private val HTTP_OK_RANGE = 200..299
        private const val ISO_639_1_LENGTH = 2

        /**
         * The pinned language as ISO-639-1, or null to let the service detect it. Whisper's few
         * longer codes ("haw", "yue") are not ISO-639-1 and are left to detection.
         */
        private val PRINTABLE_ASCII = '!'..'~'

        /** Whether [key] can travel in a header at all: printable ASCII, no spaces. */
        fun isPlausibleKey(key: String): Boolean = key.isNotEmpty() && key.all { it in PRINTABLE_ASCII }

        /** The one longer code sent as is: OpenAI's guide lists `yue` among accepted ISO 639-3 codes. */
        private const val CANTONESE = "yue"

        fun isoLanguage(language: String?): String? =
            language?.trim()?.lowercase()?.takeIf {
                it == CANTONESE || (it.length == ISO_639_1_LENGTH && it.all(Char::isLetter))
            }
    }
}

/**
 * [HttpPoster] over [HttpsOnly], the app's only way to open a connection. [policy] is [HttpsOnly.HTTPS] for the built-in
 * services; the custom server passes its own (http only per [com.baba.callvault.system.net.CleartextConsent]). Redirects are
 * followed by hand: the key never travels to another origin, and call audio is never re-sent to one (W3-G13 §17.5).
 */
class UrlConnectionPoster(
    private val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = READ_TIMEOUT_MS,
    private val policy: HttpsOnly.Policy = HttpsOnly.HTTPS,
) : HttpPoster {

    override fun post(url: String, headers: Map<String, String>, body: ByteArray): HttpReply {
        val opened = HttpsOnly.open(HttpsOnly.Request(url, headers, body, connectTimeoutMs, readTimeoutMs), policy)
        if (opened is HttpsOnly.Result.Refused) return HttpReply.refused(opened.cause)
        val connection = (opened as HttpsOnly.Result.Opened).connection
        try {
            val status = opened.status
            if (status in 200..299) {
                return HttpReply(status, connection.inputStream.use { readCapped(it) }.toString(Charsets.UTF_8))
            }
            // A refusal: its body is read (4 KB, 5 s) to classify container and timing refusals; it is never surfaced (see CloudError), logged or stored.
            // Headers first: the body's deadline may disconnect the connection (review rv-i7-b3 round 2).
            val retryAfter = connection.getHeaderField("Retry-After")
            val errorBody = ErrorBody.read({ connection.readTimeout = it }, onDeadline = { connection.disconnect() }) { connection.errorStream }
            return HttpReply(status, "", retryAfter, errorBody)
        } finally {
            connection.disconnect()
        }
    }

    /** At most [MAX_REPLY_BYTES]: a server that answers without end must not run the heap out. */
    private fun readCapped(input: java.io.InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return out.toByteArray()
            if (out.size() + read > MAX_REPLY_BYTES) throw IOException("Reply larger than $MAX_REPLY_BYTES bytes")
            out.write(buffer, 0, read)
        }
    }

    private companion object {
        /** 📐 Hours of segments in verbose_json fit in far less; one pass is at most six minutes. */
        const val MAX_REPLY_BYTES = 5 * 1024 * 1024
        const val BUFFER_BYTES = 16 * 1024
        const val CONNECT_TIMEOUT_MS = 20_000

        /** OpenRouter says upstream providers time out after 60 s; this leaves room for the upload. */
        const val READ_TIMEOUT_MS = 120_000
    }
}
