/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import com.baba.callvault.system.net.HttpsOnly
import com.baba.callvault.utils.AppLogger
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Minimal GitHub Releases client for the in-app updater. Unauthenticated (public repo; the
 * 60 req/hour/IP limit is far above the daily check cadence), no extra dependencies.
 */
object GitHubReleases {

    private const val TAG = "CV:GitHubReleases"
    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/madkongo/CallVault/releases/latest"

    /** The release page users can open when an automatic path fails. */
    const val RELEASES_PAGE_URL = "https://github.com/madkongo/CallVault/releases/latest"

    private const val APK_ASSET_NAME = "CallVault.apk"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    /** Download attempts before giving up. Each attempt RESUMES from the bytes already on disk. */
    private const val MAX_DOWNLOAD_ATTEMPTS = 6
    /** Backoff before a resume attempt, so a flapping connection isn't hammered. */
    private const val RETRY_DELAY_MS = 2_000L

    /**
     * How long a second download of the same file waits for the first to end (#563). A stopped download ends within a
     * moment (its connection is dropped); the longest an unstopped one can hold on is one read timeout, so this is
     * that plus margin. Past it the newer call fails cleanly and writes nothing.
     */
    private const val WRITER_WAIT_MS = READ_TIMEOUT_MS + 5_000L
    private const val WRITER_WAIT_SLICE_MS = 250L
    private const val NETWORK_CHECK_EVERY_NS = 1_000_000_000L
    private const val HTTP_RANGE_NOT_SATISFIABLE = 416

    /**
     * @param tag          The release tag, e.g. "v1.2.4".
     * @param apkUrl       Direct download URL of the [APK_ASSET_NAME] asset.
     * @param apkSizeBytes Advertised asset size, used as a sanity check after download.
     */
    data class ReleaseInfo(val tag: String, val apkUrl: String, val apkSizeBytes: Long)

    /** What a release check found: a release, "nothing usable there", or "could not ask" (#563). */
    sealed interface LatestRelease {
        data class Found(val release: ReleaseInfo) : LatestRelease
        /** The server answered, and its latest release is not one we can install (draft, prerelease, no APK asset). */
        data object NoRelease : LatestRelease
        /** No usable answer: a failed status, a timeout, a refusal or a body that is not a release. */
        data class Unreachable(val cause: DownloadCause) : LatestRelease
    }

    /**
     * Fetches and parses the latest release. Blocking network I/O: call from a worker thread. "Nothing newer" and "could not ask" are
     * different answers (#563): a failed status (5xx, a 403 rate limit), a timeout, a refusal and a reply that is not a release are
     * [LatestRelease.Unreachable]; only an answer that holds no installable release is [LatestRelease.NoRelease].
     * @param overrideUrl TEST-ONLY: fetch this release API URL instead of `/latest`, and accept a prerelease/draft target. Null in normal use.
     */
    fun fetchLatest(overrideUrl: String? = null, cache: ReleaseEtagCache? = null): LatestRelease {
        val url = overrideUrl ?: LATEST_RELEASE_URL
        val fetched = try {
            fetchBody(url, cache)
        } catch (e: Exception) {
            AppLogger.w(TAG, "Latest-release query failed: ${e.message}")
            return LatestRelease.Unreachable(DownloadCause(error = e.javaClass))
        }
        val text = when (fetched) {
            is FetchedBody.Failed -> return LatestRelease.Unreachable(fetched.cause)
            is FetchedBody.Text -> fetched.text
        }
        // An HTML error page or a cut-off body is a failed check, not "no newer release".
        try {
            JSONObject(text)
        } catch (e: org.json.JSONException) {
            AppLogger.w(TAG, "Latest-release reply is not JSON: ${e.message}")
            return LatestRelease.Unreachable(DownloadCause(error = e.javaClass))
        }
        return parseLatestRelease(text, allowPrerelease = overrideUrl != null)?.let { LatestRelease.Found(it) } ?: LatestRelease.NoRelease
    }

    /** The release if there is one, else null; for callers that do not need to tell a failed check from nothing newer. */
    fun fetchLatestRelease(overrideUrl: String? = null, cache: ReleaseEtagCache? = null): ReleaseInfo? =
        (fetchLatest(overrideUrl, cache) as? LatestRelease.Found)?.release

    private sealed interface FetchedBody {
        data class Text(val text: String) : FetchedBody
        data class Failed(val cause: DownloadCause) : FetchedBody
    }

    /**
     * The release reply as text. With a [cache], sends If-None-Match; a 304 returns the stored body, so the caller
     * cannot tell it from a fresh reply (review R26). Any other status than 200/304 is a failed check.
     */
    private fun fetchBody(url: String, cache: ReleaseEtagCache?): FetchedBody {
        val cached = cache?.get(url)
        val headers = buildMap {
            put("Accept", "application/vnd.github+json")
            if (cached != null) put("If-None-Match", cached.etag)
        }
        // https only (or this phone's loopback, for the test override): W3-G13 §2.5. Redirects are followed by hand.
        val opened = HttpsOnly.open(HttpsOnly.Request(url, headers, null, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS), HttpsOnly.HTTPS)
        if (opened is HttpsOnly.Result.Refused) {
            AppLogger.w(TAG, "Latest-release query refused before sending: ${opened.cause}")
            return FetchedBody.Failed(DownloadCause(reason = DownloadReason.REFUSED))
        }
        val connection = (opened as HttpsOnly.Result.Opened).connection
        try {
            val code = opened.status
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED && cached != null) {
                AppLogger.d(TAG, "Latest release unchanged (304)")
                return FetchedBody.Text(cached.body)
            }
            if (code != HttpURLConnection.HTTP_OK) {
                AppLogger.w(TAG, "Latest-release query failed: HTTP $code")
                return FetchedBody.Failed(DownloadCause(httpStatus = code))
            }
            val text = connection.inputStream.bufferedReader().use { it.readText() }
            val etag = connection.getHeaderField("ETag")
            if (cache != null && !etag.isNullOrBlank()) cache.put(url, etag, text)
            return FetchedBody.Text(text)
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Parses a GitHub release JSON payload. Drafts and prereleases return null unless
     * [allowPrerelease] (the test-override path) — the `/latest` endpoint should never serve them,
     * but a manual check costs nothing.
     */
    fun parseLatestRelease(json: String, allowPrerelease: Boolean = false): ReleaseInfo? = runCatching {
        val root = JSONObject(json)
        if (root.optBoolean("draft")) return null
        if (!allowPrerelease && root.optBoolean("prerelease")) return null
        val tag = root.optString("tag_name").ifBlank { return null }
        val assets = root.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            if (asset.optString("name") == APK_ASSET_NAME) {
                val url = asset.optString("browser_download_url").ifBlank { return null }
                // Refuse a cleartext download URL — the pinned-cert check is the integrity gate, but
                // the transport must still be TLS so the bytes can't be tampered in flight.
                if (!url.startsWith("https://")) return null
                // A missing/zero advertised size means we can't sanity-check the download; treat as
                // untrustworthy metadata rather than skipping the check.
                val size = asset.optLong("size")
                if (size <= 0L) return null
                return ReleaseInfo(tag = tag, apkUrl = url, apkSizeBytes = size)
            }
        }
        null
    }.getOrElse { e ->
        AppLogger.w(TAG, "Failed to parse latest-release JSON: ${e.message}")
        null
    }

    /**
     * Downloads [release]'s APK to [destination]. Blocking; call from a worker thread.
     *
     * RESUMABLE + retried: a large APK over a flaky mobile network commonly stalls or drops. Instead
     * of restarting the whole ~80 MB transfer, each of up to [MAX_DOWNLOAD_ATTEMPTS] attempts RESUMES
     * from the bytes already on disk via an HTTP `Range` request, so partial progress is never lost
     * (across a stall, a dropped connection, or even a worker rerun — the partial file persists).
     * A partial larger than the target (checked in EVERY attempt, #563), a server that ignores `Range`
     * (200 instead of 206) and a 416 answer (the partial is past the asset's end) all restart clean.
     * Verified against the advertised size on completion.
     *
     * One writer per file (#563): the destination's slot is held for the whole call, so a second call for the same file
     * waits for the first (at most [writerWaitMs]) and never writes beside it.
     *
     * [cancel] ends the call promptly: the open connection is dropped, no attempt starts and no back-off runs after it.
     * The partial file is kept, so the rerun resumes. A stopped call returns false; the caller reads [DownloadCancel.isCancelled]
     * to tell it from a real failure.
     *
     * @param onProgress invoked with the download percentage (0-100), throttled to whole-percent
     *                   changes; resumes report against bytes-already-on-disk so the bar never resets. Never called after a stop.
     * @return true when the file was fully written (and size-checked).
     */
    fun downloadApk(
        release: ReleaseInfo,
        destination: File,
        onProgress: (Int) -> Unit = {},
        cancel: DownloadCancel = DownloadCancel(),
        retryDelayMs: Long = RETRY_DELAY_MS,
        writerWaitMs: Long = WRITER_WAIT_MS,
        onEvent: (DownloadEvent, Int, DownloadCause?) -> Unit = { _, _, _ -> },
    ): Boolean {
        val slot = writerSlot(destination)
        if (!acquireSlot(slot, cancel, writerWaitMs)) {
            if (cancel.isCancelled) AppLogger.i(TAG, "APK download stopped while waiting for the earlier download of this file")
            else {
                AppLogger.w(TAG, "APK download: the earlier download of this file did not end in time; not writing beside it")
                emit(onEvent, DownloadEvent.WRITER_WAIT_TIMEOUT, 0)
            }
            return false
        }
        try {
            return downloadLocked(release, destination, onProgress, cancel, retryDelayMs, onEvent)
        } finally {
            slot.release()
        }
    }

    private fun downloadLocked(
        release: ReleaseInfo,
        destination: File,
        onProgress: (Int) -> Unit,
        cancel: DownloadCancel,
        retryDelayMs: Long,
        onEvent: (DownloadEvent, Int, DownloadCause?) -> Unit,
    ): Boolean {
        val total = release.apkSizeBytes
        destination.parentFile?.mkdirs()
        // Nothing reported once stopped: the worker's progress sink is already dead ("not in a RUNNING state").
        val progress: (Int) -> Unit = { percent -> if (!cancel.isCancelled) onProgress(percent) }

        var lastCause: DownloadCause? = null
        repeat(MAX_DOWNLOAD_ATTEMPTS) { attempt ->
            if (cancel.isCancelled || cancel.stopIfNetworkNotAllowed()) return stopped()
            var alreadyHave = destination.length() // 0 when there is no file
            // A partial longer than the asset can never be resumed (a Range at or past the end is a 416): start clean.
            // Checked here, in every attempt, not once before the loop (#563: two writers pushed it past the end mid-loop).
            if (alreadyHave > total) {
                AppLogger.w(TAG, "Partial download is longer than the asset; deleting it and starting over")
                emit(onEvent, DownloadEvent.OVERSIZE_RESTART, attempt + 1)
                if (!discard(destination)) return false
                alreadyHave = 0L
            }
            if (alreadyHave == total) {
                progress(100)
                return true
            }
            lastCause = null // the cause of THIS attempt: a stale 503 must not be named for a later truncated stream
            val ok = runCatching {
                downloadAttempt(release, destination, alreadyHave, total, progress, cancel, { lastCause = it }) { emit(onEvent, it, attempt + 1) }
            }.getOrElse { e ->
                if (cancel.isCancelled) return stopped()
                AppLogger.w(TAG, "Download attempt ${attempt + 1}/$MAX_DOWNLOAD_ATTEMPTS failed: ${e.message}")
                lastCause = DownloadCause(error = e.javaClass)
                false
            }
            if (cancel.isCancelled) return stopped()
            if (ok && destination.length() == total) return true
            // Keep the partial file for the next attempt to resume from; back off briefly first (a stop cuts it short).
            if (attempt < MAX_DOWNLOAD_ATTEMPTS - 1 && cancel.sleepUnlessCancelled(retryDelayMs)) return stopped()
        }

        emit(onEvent, DownloadEvent.GAVE_UP, MAX_DOWNLOAD_ATTEMPTS, lastCause)
        AppLogger.w(TAG, "APK download gave up after $MAX_DOWNLOAD_ATTEMPTS attempts (have ${destination.length()}/$total)")
        return false
    }

    /** Deletes an unusable partial. False when it is still there (the caller gives this attempt up rather than append to it). */
    private fun discard(destination: File): Boolean = destination.delete() || destination.length() == 0L

    /** A report must never break the download it describes. */
    private fun emit(onEvent: (DownloadEvent, Int, DownloadCause?) -> Unit, event: DownloadEvent, attempt: Int, cause: DownloadCause? = null) {
        runCatching { onEvent(event, attempt, cause) }
    }

    private fun stopped(): Boolean {
        AppLogger.i(TAG, "APK download stopped; the partial file is kept for the rerun")
        return false
    }

    /** One slot per destination path, for the life of the process: the set of files is a handful of release tags. */
    private val writerSlots = ConcurrentHashMap<String, Semaphore>()

    private fun writerSlot(destination: File) =
        writerSlots.getOrPut(destination.absoluteFile.path) { Semaphore(1) }

    /** Waits up to [waitMs] for the slot, in short slices so a stop of THIS call is noticed. False: stopped or timed out. */
    private fun acquireSlot(slot: Semaphore, cancel: DownloadCancel, waitMs: Long): Boolean {
        val deadline = System.nanoTime() + waitMs * 1_000_000L
        while (!cancel.isCancelled) {
            val left = (deadline - System.nanoTime()) / 1_000_000L
            if (left <= 0L) return slot.tryAcquire()
            val got = try {
                slot.tryAcquire(minOf(left, WRITER_WAIT_SLICE_MS), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                // An interrupt is a stop, not a wait that ran out: the run ends as stopped and the interrupt is consumed.
                cancel.cancel()
                return false
            }
            if (got) {
                if (!cancel.isCancelled) return true
                slot.release()
                return false
            }
        }
        return false
    }

    /**
     * One download attempt, resuming from [alreadyHave] bytes. Returns true only if the transfer
     * reached [total]; throws on network errors (the caller retries). Appends on a 206 resume;
     * restarts (truncates) if the server returns 200 (ignored the Range) or [alreadyHave] is 0.
     * A 416 on a resume means the partial is unusable (GitHub answers it only for a Range at or past the end): it is
     * deleted and this same attempt asks again for the whole file, not the same Range (#563).
     */
    private fun downloadAttempt(
        release: ReleaseInfo,
        destination: File,
        alreadyHave: Long,
        total: Long,
        onProgress: (Int) -> Unit,
        cancel: DownloadCancel,
        noteCause: (DownloadCause) -> Unit,
        event: (DownloadEvent) -> Unit,
    ): Boolean {
        var have = alreadyHave
        while (true) {
            // The asset URL redirects to a CDN: followed by hand, https only. The Range header travels to the CDN with the GET
            // (W3-G13 §17.5 amendment, round 2), so a resume stays a 206; a CDN that ignores it answers 200 and the file starts over.
            val headers = if (have > 0L) mapOf("Range" to "bytes=$have-") else emptyMap()
            // onConnection hands every hop's connection to [cancel], so a stop can drop it mid-connect or mid-read.
            val opened = HttpsOnly.open(
                HttpsOnly.Request(release.apkUrl, headers, null, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS), HttpsOnly.HTTPS,
            ) { cancel.attach(it) }
            if (opened is HttpsOnly.Result.Refused) {
                AppLogger.w(TAG, "APK download refused before sending: ${opened.cause}")
                noteCause(DownloadCause(reason = DownloadReason.REFUSED))
                return false
            }
            val connection = (opened as HttpsOnly.Result.Opened).connection
            try {
                // A stop that landed while the request was on its way: the answer is not acted on. Nothing is deleted or truncated, the
                // rerun resumes the partial (a disconnect before the connect does nothing on Android, so this look is what ends it).
                if (cancel.isCancelled) return false
                val code = opened.status
                if (code == HTTP_RANGE_NOT_SATISFIABLE && have > 0L) {
                    AppLogger.w(TAG, "APK download HTTP $code on a resume; deleting the partial and asking for the whole file")
                    event(DownloadEvent.RANGE_REFUSED_RESTART)
                    if (cancel.isCancelled) return false
                    if (!discard(destination)) { noteCause(DownloadCause(reason = DownloadReason.NOT_DELETED)); return false }
                    have = 0L
                    continue
                }
                // A 206 is appended only when it says it starts exactly where the file ends and describes the same asset; any other
                // answer (a different start, a different total, no Content-Range) means the bytes would not line up: start over.
                if (code == HttpURLConnection.HTTP_PARTIAL && !contentRangeMatches(connection.getHeaderField("Content-Range"), have, total)) {
                    AppLogger.w(TAG, "APK download: the 206 reply does not continue the partial file; starting over")
                    event(DownloadEvent.RANGE_MISMATCH_RESTART)
                    if (cancel.isCancelled || have == 0L) return false
                    if (!discard(destination)) { noteCause(DownloadCause(reason = DownloadReason.NOT_DELETED)); return false }
                    have = 0L
                    continue
                }
                return copyBody(connection, code, destination, have, total, onProgress, cancel, noteCause)
            } finally {
                cancel.attach(null)
                connection.disconnect()
            }
        }
    }

    private val CONTENT_RANGE = Regex("""^bytes (\d+)-(\d+)/(\d+)$""")

    /** True when [header] is `bytes <from>-<last>/<total>` with from == [have], last == total - 1 and the asset's own size. */
    internal fun contentRangeMatches(header: String?, have: Long, total: Long): Boolean {
        val m = CONTENT_RANGE.find(header?.trim().orEmpty()) ?: return false
        val from = m.groupValues[1].toLongOrNull() ?: return false
        val last = m.groupValues[2].toLongOrNull() ?: return false
        val size = m.groupValues[3].toLongOrNull() ?: return false
        return from == have && size == total && last == total - 1
    }

    private fun copyBody(
        connection: HttpURLConnection,
        code: Int,
        destination: File,
        alreadyHave: Long,
        total: Long,
        onProgress: (Int) -> Unit,
        cancel: DownloadCancel,
        noteCause: (DownloadCause) -> Unit,
    ): Boolean {
        // 206 = server honoured the Range (append); 200 = full body (must restart from 0).
        val resuming = code == HttpURLConnection.HTTP_PARTIAL
        if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
            AppLogger.w(TAG, "APK download HTTP $code")
            noteCause(DownloadCause(httpStatus = code))
            return false
        }
        // Last look before the file is opened: opening it for a 200 truncates the kept partial, and a stopped run must leave it alone.
        if (cancel.isCancelled) return false
        var written = if (resuming) alreadyHave else 0L
        var lastPercent = -1
        if (total > 0L) onProgress(((written * 100) / total).toInt().coerceIn(0, 100))
        connection.inputStream.use { input ->
            java.io.FileOutputStream(destination, resuming).use { output ->
                val buffer = ByteArray(64 * 1024)
                var lastNetworkCheck = System.nanoTime()
                while (!cancel.isCancelled) {
                    // About once a second: a Wi-Fi-only download must not go on over mobile data until the system gets round to stopping it.
                    if (System.nanoTime() - lastNetworkCheck > NETWORK_CHECK_EVERY_NS) {
                        lastNetworkCheck = System.nanoTime()
                        if (cancel.stopIfNetworkNotAllowed()) break
                    }
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    written += read
                    if (total > 0L) {
                        val percent = ((written * 100) / total).toInt().coerceIn(0, 100)
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onProgress(percent)
                        }
                    }
                }
                output.flush()
            }
        }
        if (cancel.isCancelled) return false
        if (destination.length() == total) return true
        // The stream ended before the advertised size: say so, or the give-up line has nothing to name.
        noteCause(DownloadCause(reason = DownloadReason.SHORT_BODY))
        return false
    }
}

/** What the download did that needs a line in the always-on log (BabApps #563): each is a recovery or a give-up, never silent. */
enum class DownloadEvent {
    /** The partial on disk was longer than the asset: deleted, the attempt asks for the whole file. */
    OVERSIZE_RESTART,
    /** The server answered 416 to a resume: the partial was deleted and the whole file asked for. */
    RANGE_REFUSED_RESTART,
    /** A 206 reply did not continue the partial (start, size or header): the partial was deleted, the whole file asked for. */
    RANGE_MISMATCH_RESTART,
    /** The earlier download of the same file did not end in time: this one wrote nothing. */
    WRITER_WAIT_TIMEOUT,
    /** Every attempt failed. */
    GAVE_UP,
}

/** Why the last attempt failed, for the give-up line (#563): an HTTP status, an exception class or a [DownloadReason], never a URL or a message. */
data class DownloadCause(val httpStatus: Int? = null, val error: Class<out Throwable>? = null, val reason: DownloadReason? = null) {
    /** True when the failure says the phone has no network (not a server answer). */
    val isNoNetwork: Boolean get() = error?.let {
        java.net.UnknownHostException::class.java.isAssignableFrom(it) ||
            java.net.ConnectException::class.java.isAssignableFrom(it) ||
            java.net.NoRouteToHostException::class.java.isAssignableFrom(it)
    } == true
}

/** Why an attempt failed when it has neither an HTTP status nor an exception (#563): the request was refused before sending, the body ended short, a partial could not be deleted. */
enum class DownloadReason { REFUSED, SHORT_BODY, NOT_DELETED }
