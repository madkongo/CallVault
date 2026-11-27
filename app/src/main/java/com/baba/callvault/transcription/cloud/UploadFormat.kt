/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

/**
 * How a recording's own bytes are named when they are uploaded as they are, without decoding.
 *
 * Decoding to WAV for upload cost ~20 s per five-minute pass on the OP9 (Android's Opus decoder runs
 * ~12-15x real time), against ~2 s for the upload and the answer. The services decode compressed audio
 * themselves, so the recording goes up as it is wherever its container is one they take.
 *
 * Accepted list: Groq's documented types (flac, mp3, mp4, mpeg, mpga, m4a, ogg, wav, webm). OpenRouter and
 * Custom servers are not guaranteed to take all of them; a refusal falls back to WAV (see [CloudTranscriber]).
 */
object UploadFormat {

    /** The name and content type to upload under. */
    data class Named(val fileName: String, val contentType: String)

    /**
     * 📐 The largest recording sent in one piece. Under the 25 MB upload limit Groq and OpenRouter state,
     * with room for the multipart framing. Opus at the app's default 24 kbps is ~3 KB/s, so this is about
     * 1 h 50 min of call — anything shorter goes up in ONE pass, with no seam at all. Larger files (or other formats) are cut into passes.
     */
    const val SINGLE_UPLOAD_MAX_BYTES = 20L * 1024 * 1024

    private val BY_EXTENSION = mapOf(
        // An .opus file is Ogg; Groq's list names the container, so it goes up as .ogg.
        "ogg" to Named("audio.ogg", "audio/ogg"),
        "oga" to Named("audio.ogg", "audio/ogg"),
        "opus" to Named("audio.ogg", "audio/ogg"),
        "m4a" to Named("audio.m4a", "audio/mp4"),
        "mp4" to Named("audio.mp4", "audio/mp4"),
        "mp3" to Named("audio.mp3", "audio/mpeg"),
        "mpeg" to Named("audio.mpeg", "audio/mpeg"),
        "mpga" to Named("audio.mpga", "audio/mpeg"),
        "wav" to Named("audio.wav", "audio/wav"),
        "flac" to Named("audio.flac", "audio/flac"),
        "webm" to Named("audio.webm", "audio/webm"),
    )

    /** The upload name for a file called [fileName], or null when its type is not one the services take. */
    fun forFileName(fileName: String?): Named? {
        val extension = fileName?.substringAfterLast('.', "")?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return BY_EXTENSION[extension]
    }

    /**
     * The longest call sent in one request. A request is answered only when the whole call is done, and
     * [CloudTranscriptionClient.READ_TIMEOUT_MS] waits 120 s for that: a 48-minute call on a self-hosted
     * GPU server took longer, timed out, and was sent again whole (BabApps item 106). Longer calls go in
     * five-minute passes, each answered well inside the wait.
     */
    const val SINGLE_UPLOAD_MAX_DURATION_MS = 10L * 60 * 1000

    /**
     * 📐 The largest file of UNKNOWN length sent whole (G10 §5.1, #106, N2-125, H8): 10 minutes at 8 kbps, the lowest
     * bitrate CallVault offers (ScrcpyAudioCodec `AUDIO_BIT_RATE_OPTIONS`), for Opus and AAC alike, so it stands in for
     * [SINGLE_UPLOAD_MAX_DURATION_MS] when the length cannot be read. Imports have unknown bitrates; speech codecs below
     * 8 kbps (AMR-NB) are not in the accepted list, so they never go whole.
     */
    const val UNKNOWN_WHOLE_MAX_BYTES = 600L * 1024

    /** Whether [durationMs] says nothing about the length: absent, 0 or negative. */
    fun isUnknownLength(durationMs: Long?): Boolean = durationMs == null || durationMs <= 0L

    /**
     * Whether a file of [sizeBytes] named [fileName] and [durationMs] long can go up whole, in one request: a known
     * length up to [SINGLE_UPLOAD_MAX_DURATION_MS] and [SINGLE_UPLOAD_MAX_BYTES]; an unknown one (null or ≤ 0) only up
     * to [UNKNOWN_WHOLE_MAX_BYTES]. A larger unknown-length file goes in container pieces ([SequentialRemux]).
     */
    fun sendsWhole(fileName: String?, sizeBytes: Long, durationMs: Long?): Boolean {
        if (forFileName(fileName) == null || sizeBytes <= 0L) return false
        return if (isUnknownLength(durationMs)) {
            sizeBytes <= UNKNOWN_WHOLE_MAX_BYTES
        } else {
            sizeBytes <= SINGLE_UPLOAD_MAX_BYTES && durationMs!! <= SINGLE_UPLOAD_MAX_DURATION_MS
        }
    }

    /**
     * The container a cut pass is remuxed into (no re-encode), by the track's codec, or null when only a
     * decode to WAV will do. Opus → Ogg, AAC → MPEG-4: the two the app records, and the two
     * `MediaMuxer` writes on Android 10+.
     */
    fun forRemuxedCodec(trackMime: String?): Named? = when (trackMime) {
        "audio/opus" -> Named("chunk.ogg", "audio/ogg")
        "audio/mp4a-latm" -> Named("chunk.m4a", "audio/mp4")
        else -> null
    }
}
