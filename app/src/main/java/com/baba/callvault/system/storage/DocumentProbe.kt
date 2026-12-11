/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DriveLines

/** What asking the provider about one document said. UNKNOWN is never "gone". */
enum class DocState { PRESENT, MISSING, UNKNOWN }

/**
 * [DocumentProbe.probe]'s answer with the reason behind an UNKNOWN (BabApps #557), for the callers that must say why a copy was kept.
 *
 * @param missingFileReport the provider threw the IllegalArgumentException that is its way of saying "no such file" inside a tree
 *   ([com.baba.callvault.data.recordings.DeviceFolderRescan.isMissingFileReport]). The state stays UNKNOWN: on its own it proves
 *   nothing; [com.baba.callvault.data.recordings.DeviceCopyCheck] believes it only next to a folder listing without the name.
 * @param failure the class of what the query threw, when it threw.
 */
data class DocAnswer(
    val state: DocState,
    val why: DocUnknownWhy = DocUnknownWhy.NONE,
    val missingFileReport: Boolean = false,
    val failure: kotlin.reflect.KClass<out Throwable>? = null,
    /** Which document the missing-file report names ("Missing file for <id> at …"): the copy, or its FOLDER when that is gone. Never logged. */
    val missingDocumentId: String? = null,
)

/** Why a probe answered UNKNOWN; NONE when it did not. */
enum class DocUnknownWhy { NONE, THREW, NO_CURSOR, PROVIDER_ERROR, LOADING, OFFLINE_NOT_FOUND, TIMED_OUT, BUSY }

/**
 * Asks the provider about ONE document directly (BabApps #431 follow-up). [androidx.documentfile.provider.DocumentFile.exists] turns
 * every provider error into "false", so a lost grant, an unmounted card, a provider that is not ready or a Drive glitch read as
 * "the file is gone". Here only a FileNotFoundException or an answer with no rows is MISSING; a row is PRESENT; any other exception, a
 * null cursor or no answer is UNKNOWN. A caller must never delete data on UNKNOWN.
 */
object DocumentProbe {
    /** Whether the device has a validated network right now. A seam for tests; the real answer is NET_CAPABILITY_VALIDATED. */
    @androidx.annotation.VisibleForTesting
    internal var networkValidated: (Context) -> Boolean = { context ->
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        cm?.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    /**
     * How long one provider query may run before the answer is UNKNOWN (BabApps #528, row 50). A provider is free to take longer; we just
     * stop waiting. Kept shorter than every outer bound a caller applies (PinnedCopyResolver's 5 s), so the probe's own line is the one logged.
     */
    const val QUERY_TIMEOUT_MS = 4_000L

    /**
     * Most provider queries in flight at once PER PROVIDER AUTHORITY. A hung provider holds its thread (a DocumentsProvider document query
     * does not honour the CancellationSignal), so its next probes are answered UNKNOWN at once. Slots are per authority so a hung cloud
     * provider can never starve the local external-storage provider's probes.
     */
    const val MAX_PER_AUTHORITY = 2

    /** The timeout in force; a seam for tests, [QUERY_TIMEOUT_MS] in the app. */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var queryTimeoutMs: Long = QUERY_TIMEOUT_MS

    /** One authority's running queries, and which stuck-spell lines were already written (one line of each kind per spell, not per probe). */
    private class Slots {
        val running = java.util.concurrent.atomic.AtomicInteger(0)
        val timedOutLogged = java.util.concurrent.atomic.AtomicBoolean(false)
        val busyLogged = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    private val slots = java.util.concurrent.ConcurrentHashMap<String, Slots>()

    // Unbounded in size on purpose: the per-authority cap is the bound, and a thread that is not busy ends after 10 s.
    private val executor = java.util.concurrent.ThreadPoolExecutor(
        0, Int.MAX_VALUE, 10L, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue(),
    ) { r -> Thread(r, "cv-doc-probe").apply { isDaemon = true } }

    /** Queries still running for [authority] (a seam for tests, which wait for this to reach zero before the next test). */
    @androidx.annotation.VisibleForTesting
    internal fun runningFor(authority: String): Int = slots[authority]?.running?.get() ?: 0

    /** What the provider said, before the network rule turns an empty answer into MISSING or UNKNOWN. */
    private enum class Raw { PRESENT, EMPTY, UNKNOWN }

    /** [Raw] with the reason behind an UNKNOWN. */
    private data class RawAnswer(
        val kind: Raw,
        val why: DocUnknownWhy = DocUnknownWhy.NONE,
        val missingFileReport: Boolean = false,
        val failure: kotlin.reflect.KClass<out Throwable>? = null,
        val missingDocumentId: String? = null,
    )

    private fun unknown(why: DocUnknownWhy, e: Throwable? = null, missingFileReport: Boolean = false, missingDocumentId: String? = null) =
        RawAnswer(Raw.UNKNOWN, why, missingFileReport, e?.let { it::class }, missingDocumentId)

    /** AOSP FileSystemProvider's words for the document it could not find: "Missing file for <document id> at <path>". */
    private val MISSING_FILE_FOR = Regex("Missing file for (.+?) at /")

    private fun isLocalProvider(uri: Uri) = uri.authority == "com.android.externalstorage.documents"

    fun stateOf(context: Context, uri: Uri): DocState = probe(context, uri).state

    /** [stateOf] with the reason behind an UNKNOWN (BabApps #557). Same bound, same rules. */
    fun probe(context: Context, uri: Uri): DocAnswer {
        val raw = askProvider(context, uri)
        return when (raw.kind) {
            Raw.PRESENT -> DocAnswer(DocState.PRESENT)
            // "Not found" from a cloud (non-local) provider is believed only with a validated network: offline, a cloud provider
            // answers "not found" for files that are there. The same rule as the folder probe.
            Raw.EMPTY ->
                if (!isLocalProvider(uri) && !runCatching { networkValidated(context) }.getOrDefault(false)) DocAnswer(DocState.UNKNOWN, DocUnknownWhy.OFFLINE_NOT_FOUND)
                else DocAnswer(DocState.MISSING)
            Raw.UNKNOWN -> DocAnswer(DocState.UNKNOWN, raw.why, raw.missingFileReport, raw.failure, raw.missingDocumentId)
        }
    }

    /**
     * One bounded query. It runs on its own thread; after [queryTimeoutMs] the caller stops waiting and the answer is UNKNOWN (never
     * MISSING), so a provider that hangs can never lead to a delete. The query's [CancellationSignal] is cancelled then, but a document
     * query on a DocumentsProvider does not take a signal, so the thread stays held until the provider returns. The future is NEVER
     * cancelled: the task always runs to its end and gives its slot back itself, so no slot is ever lost. The thread is a daemon.
     */
    private fun askProvider(context: Context, uri: Uri): RawAnswer = when (val r = bounded(context, uri.authority.orEmpty()) { signal -> queryOnce(context, uri, signal) }) {
        is Bounded.Value -> r.value
        is Bounded.Failed -> unknown(r.why, r.failure)
    }

    /** What a [bounded] read gave: its value, or why there is none (every such case is UNKNOWN to the caller). */
    sealed interface Bounded<out T> {
        data class Value<T>(val value: T) : Bounded<T>
        data class Failed(val why: DocUnknownWhy, val failure: Throwable? = null) : Bounded<Nothing>
    }

    /**
     * Runs one provider read for [authority] under the probe's bound and per-authority cap (BabApps #528, row 50; reused for the
     * folder listing of BabApps #557). A read that throws, times out or finds the slots full is [Bounded.Failed], never a value.
     */
    fun <T> bounded(context: Context, authority: String, timeoutMs: Long = queryTimeoutMs, read: (CancellationSignal) -> T): Bounded<T> {
        val mine = slots.computeIfAbsent(authority) { Slots() }
        if (mine.running.incrementAndGet() > MAX_PER_AUTHORITY) {
            mine.running.decrementAndGet()
            logOnce(context, mine.busyLogged, SafeLine.of(DriveLines.DOC_PROBE_BUSY, Arg.count(MAX_PER_AUTHORITY)))
            return Bounded.Failed(DocUnknownWhy.BUSY)
        }
        val signal = CancellationSignal()
        val future = try {
            executor.submit<T> {
                try {
                    read(signal)
                } finally {
                    if (mine.running.decrementAndGet() == 0) { mine.timedOutLogged.set(false); mine.busyLogged.set(false) } // a quiet provider: the next stuck spell is logged again
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            mine.running.decrementAndGet()
            log(context, SafeLine.of(DriveLines.DOC_PROBE_FAILED, Arg.cls(e)))
            return Bounded.Failed(DocUnknownWhy.THREW, e)
        }
        return try {
            Bounded.Value(future.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS))
        } catch (e: java.util.concurrent.TimeoutException) {
            signal.cancel()
            logOnce(context, mine.timedOutLogged, SafeLine.of(DriveLines.DOC_PROBE_TIMED_OUT, Arg.ms(timeoutMs)))
            Bounded.Failed(DocUnknownWhy.TIMED_OUT)
        } catch (e: InterruptedException) {
            signal.cancel()
            Thread.currentThread().interrupt()
            log(context, SafeLine.of(DriveLines.DOC_PROBE_FAILED, Arg.cls(e)))
            Bounded.Failed(DocUnknownWhy.THREW, e)
        } catch (e: java.util.concurrent.ExecutionException) {
            log(context, SafeLine.of(DriveLines.DOC_PROBE_FAILED, Arg.cls(e.cause ?: e)))
            Bounded.Failed(DocUnknownWhy.THREW, e.cause ?: e)
        }
    }

    /** One line per stuck spell of a provider: a multi-select delete of N recordings must not write N lines into the small log. */
    private fun logOnce(context: Context, flag: java.util.concurrent.atomic.AtomicBoolean, line: SafeLine) {
        if (flag.compareAndSet(false, true)) log(context, line)
    }

    private fun log(context: Context, line: SafeLine) {
        runCatching { UsbDebuggingEvents.record(context, line) }
    }

    private fun queryOnce(context: Context, uri: Uri, signal: CancellationSignal): RawAnswer = try {
        val cursor = context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null, signal)
        if (cursor == null) unknown(DocUnknownWhy.NO_CURSOR) else cursor.use {
            val extras = it.extras
            when {
                // The provider says it is still loading or had an error: an empty answer then means nothing.
                extras != null && extras.containsKey(DocumentsContract.EXTRA_ERROR) -> unknown(DocUnknownWhy.PROVIDER_ERROR)
                it.count > 0 -> RawAnswer(Raw.PRESENT)
                extras != null && extras.containsKey(DocumentsContract.EXTRA_LOADING) -> unknown(DocUnknownWhy.LOADING)
                else -> RawAnswer(Raw.EMPTY)
            }
        }
    } catch (e: java.io.FileNotFoundException) {
        // "No root for <volume>" is a volume that is not mounted (an SD card), never a missing file (BabApps #557 round 3).
        if (e.message?.contains("No root for") == true) unknown(DocUnknownWhy.THREW, e) else RawAnswer(Raw.EMPTY)
    } catch (e: IllegalArgumentException) {
        // Android's own storage provider says "no such file inside this tree" with an IllegalArgumentException (BabApps #557). It stays
        // UNKNOWN here, but is flagged: the delete believes it only next to a folder listing that lacks the name (DeviceCopyCheck).
        val report = com.baba.callvault.data.recordings.DeviceFolderRescan.isMissingFileReport(e)
        unknown(DocUnknownWhy.THREW, e, report, if (report) e.message?.let { MISSING_FILE_FOR.find(it)?.groupValues?.get(1) } else null)
    } catch (e: Exception) {
        unknown(DocUnknownWhy.THREW, e)
    }
}
