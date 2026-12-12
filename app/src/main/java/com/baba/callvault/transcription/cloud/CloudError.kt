/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

/**
 * Why a cloud transcription did not produce a transcript, and whether waiting could change that.
 *
 * The message is ours, never the server's body: a response body is untrusted text of unknown size,
 * and some services echo request details back. It lands in the transcript row's error and in logs.
 */
class CloudError(
    val kind: Kind,
    message: String,
    /** The HTTP status when there was one, for the log line. */
    val httpStatus: Int? = null,
    /**
     * What the refusal's body said about the format (G10 §5.2), read once by [FormatRefusal] and kept as our own words
     * only: the body itself is never kept here.
     */
    val refusal: FormatRefusal.Verdict = FormatRefusal.NONE,
    /** How long the refusal's body was (at most [ErrorBody.MAX_BYTES]), for the `cloud container:` line. Never its text. */
    val bodyBytes: Int = 0,
) : Exception(message) {

    enum class Kind(val isRetryable: Boolean) {
        /** No key saved, or Custom is missing its address or model. Retrying cannot help. */
        NOT_SET_UP(false),

        /** 401/403: the service refused the key. Retrying would only be refused again. */
        BAD_KEY(false),

        /** 413: this chunk was too large for the service. */
        TOO_LARGE(false),

        /** 429, 5xx, a timeout or no network: worth trying again after a back-off. */
        RETRY_LATER(true),

        /** The answer had words but no timings — saving untimed text would break seek and speakers. */
        NO_SEGMENTS(false),

        /** Any other refusal (400, 404 …): usually a model name the service does not have. */
        REJECTED(false),
    }

    val isRetryable: Boolean get() = kind.isRetryable

    /** Waiting for the user's OK to send over plain http ([httpOkNeeded]). */
    val isHttpOkNeeded: Boolean get() = message == HTTP_OK_NEEDED

    /**
     * What a refusal of the request (400 or 415 only) said about the container (G10 §5.2): [FormatRefusal.Reading.FORMAT]
     * only on a positive reading, NONE for a bare or ambiguous 400. Null for every other error: a 404 or 422 is usually a
     * model the service does not have, which WAV would not fix (review 2026-11-20, R21).
     */
    val containerReading: FormatRefusal.Reading?
        get() = if (kind == Kind.REJECTED && (httpStatus == HTTP_BAD_REQUEST || httpStatus == HTTP_UNSUPPORTED_MEDIA)) {
            refusal.reading
        } else {
            null
        }

    /** How long a 429 or 503 asked us to wait (its Retry-After header), when it said. */
    var retryAfterMs: Long? = null
        private set

    /** This error carrying the wait the service asked for. */
    fun withRetryAfter(ms: Long?): CloudError = apply { retryAfterMs = ms }

    companion object {
        private const val HTTP_BAD_REQUEST = 400
        private const val HTTP_UNSUPPORTED_MEDIA = 415
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_TOO_LARGE = 413
        private const val HTTP_TOO_MANY = 429
        private const val HTTP_SERVER_ERRORS = 500

        /**
         * The error for a non-2xx [status] from [service]. [body] (the refusal's own text, bounded by [ErrorBody]) only
         * feeds [FormatRefusal]; the message stays ours.
         */
        fun forHttpStatus(status: Int, service: String, body: String = ""): CloudError {
            val refusal = FormatRefusal.classify(status, body)
            val bytes = body.toByteArray(Charsets.UTF_8).size
            return forHttpStatus(status, service, refusal, bytes)
        }

        private fun forHttpStatus(status: Int, service: String, refusal: FormatRefusal.Verdict, bodyBytes: Int): CloudError = when {
            status == HTTP_UNAUTHORIZED || status == HTTP_FORBIDDEN -> CloudError(
                Kind.BAD_KEY,
                "$service refused the key (HTTP $status). Check it in Settings, Where to transcribe.",
                status, refusal, bodyBytes,
            )
            status == HTTP_TOO_LARGE -> CloudError(
                Kind.TOO_LARGE, "$service said the audio was too large (HTTP 413).", status, refusal, bodyBytes,
            )
            status == HTTP_TOO_MANY || status >= HTTP_SERVER_ERRORS -> CloudError(
                Kind.RETRY_LATER, "$service is busy or unavailable (HTTP $status); will try again.", status, refusal, bodyBytes,
            )
            else -> CloudError(
                Kind.REJECTED,
                "$service refused the request (HTTP $status). Check the model name in Settings.",
                status, refusal, bodyBytes,
            )
        }

        fun network(service: String, cause: Throwable): CloudError = CloudError(
            Kind.RETRY_LATER,
            // A timeout after connecting means the service was reached and is still working on it. A
            // connect timeout also arrives as SocketTimeoutException, but its message names the connect.
            if (isReadTimeout(cause)) "$service took too long to answer (${cause.javaClass.simpleName}); will try again."
            else
            // The exception's class only: its message can carry the URL, never the key, but stays out.
            "Could not reach $service (${cause.javaClass.simpleName}); will try again.",
        )

        private fun isReadTimeout(cause: Throwable): Boolean =
            cause is java.net.SocketTimeoutException &&
                cause.message?.contains("connect", ignoreCase = true) != true

        fun noSegments(service: String): CloudError = CloudError(
            Kind.NO_SEGMENTS,
            "$service answered without timings, so the words cannot be lined up with the call. " +
                "Pick a model that returns segments.",
        )

        /**
         * The service refused the recording's own container AND its WAV (G10 §5.2, r2 H8): the audio itself was refused,
         * not the format, so a retry cannot help and no refusal mark is set.
         */
        fun refusedBothFormats(service: String, status: Int?): CloudError = CloudError(
            Kind.REJECTED,
            "$service refused this recording's audio in both its own format and WAV (HTTP ${status ?: HTTP_BAD_REQUEST}).",
            status,
        )

        /**
         * The service refused the recording's own container without saying why, and its first pass as WAV would be over
         * [UploadFormat.SINGLE_UPLOAD_MAX_BYTES], so WAV was not tried (G10 §5.2).
         */
        fun refusedNoWavTried(service: String, status: Int?): CloudError = CloudError(
            Kind.REJECTED,
            "$service refused this recording's audio in its own format (HTTP ${status ?: HTTP_BAD_REQUEST}), " +
                "and it is too large to try as WAV.",
            status,
        )

        /**
         * The stored cause of a send that waits for the user's OK to use plain http (W3-G13 §16.5; general r1 M1): a code, not
         * words, so the row and the notice say it in the user's language with the place to give it, the re-queue after the OK
         * finds exactly these recordings, and no host ever reaches the row or a log line.
         */
        const val HTTP_OK_NEEDED = "cv:http_ok_needed"

        /** Nothing was sent: plain http to the custom server needs the user's OK on this network first. Not retried. */
        fun httpOkNeeded(): CloudError = CloudError(Kind.NOT_SET_UP, HTTP_OK_NEEDED)

        fun notSetUp(service: String): CloudError = CloudError(
            Kind.NOT_SET_UP,
            "$service is not set up: add your key in Settings, Where to transcribe.",
        )
    }
}
