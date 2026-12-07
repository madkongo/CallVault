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

    private fun isLocalProvider(uri: Uri) = uri.authority == "com.android.externalstorage.documents"

    fun stateOf(context: Context, uri: Uri): DocState {
        // "Not found" from a cloud (non-local) provider is believed only with a validated network: offline, a cloud provider
        // answers "not found" for files that are there. The same rule as the folder probe.
        val missing = { if (!isLocalProvider(uri) && !runCatching { networkValidated(context) }.getOrDefault(false)) DocState.UNKNOWN else DocState.MISSING }
        return when (askProvider(context, uri)) {
            Raw.PRESENT -> DocState.PRESENT
            Raw.EMPTY -> missing()
            Raw.UNKNOWN -> DocState.UNKNOWN
        }
    }

    /**
     * One bounded query. It runs on its own thread; after [queryTimeoutMs] the caller stops waiting and the answer is UNKNOWN (never
     * MISSING), so a provider that hangs can never lead to a delete. The query's [CancellationSignal] is cancelled then, but a document
     * query on a DocumentsProvider does not take a signal, so the thread stays held until the provider returns. The future is NEVER
     * cancelled: the task always runs to its end and gives its slot back itself, so no slot is ever lost. The thread is a daemon.
     */
    private fun askProvider(context: Context, uri: Uri): Raw {
        val authority = uri.authority.orEmpty()
        val mine = slots.computeIfAbsent(authority) { Slots() }
        if (mine.running.incrementAndGet() > MAX_PER_AUTHORITY) {
            mine.running.decrementAndGet()
            logOnce(context, mine.busyLogged, SafeLine.of(DriveLines.DOC_PROBE_BUSY, Arg.count(MAX_PER_AUTHORITY)))
            return Raw.UNKNOWN
        }
        val signal = CancellationSignal()
        val future = try {
            executor.submit<Raw> {
                try {
                    queryOnce(context, uri, signal)
                } finally {
                    if (mine.running.decrementAndGet() == 0) { mine.timedOutLogged.set(false); mine.busyLogged.set(false) } // a quiet provider: the next stuck spell is logged again
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            mine.running.decrementAndGet()
            log(context, SafeLine.of(DriveLines.DOC_PROBE_FAILED, Arg.cls(e)))
            return Raw.UNKNOWN
        }
        return try {
            future.get(queryTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            signal.cancel()
            logOnce(context, mine.timedOutLogged, SafeLine.of(DriveLines.DOC_PROBE_TIMED_OUT, Arg.ms(queryTimeoutMs)))
            Raw.UNKNOWN
        } catch (e: InterruptedException) {
            signal.cancel()
            Thread.currentThread().interrupt()
            log(context, SafeLine.of(DriveLines.DOC_PROBE_FAILED, Arg.cls(e)))
            Raw.UNKNOWN
        } catch (e: java.util.concurrent.ExecutionException) {
            log(context, SafeLine.of(DriveLines.DOC_PROBE_FAILED, Arg.cls(e.cause ?: e)))
            Raw.UNKNOWN
        }
    }

    /** One line per stuck spell of a provider: a multi-select delete of N recordings must not write N lines into the small log. */
    private fun logOnce(context: Context, flag: java.util.concurrent.atomic.AtomicBoolean, line: SafeLine) {
        if (flag.compareAndSet(false, true)) log(context, line)
    }

    private fun log(context: Context, line: SafeLine) {
        runCatching { UsbDebuggingEvents.record(context, line) }
    }

    private fun queryOnce(context: Context, uri: Uri, signal: CancellationSignal): Raw = try {
        val cursor = context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null, signal)
        if (cursor == null) Raw.UNKNOWN else cursor.use {
            val extras = it.extras
            when {
                // The provider says it is still loading or had an error: an empty answer then means nothing.
                extras != null && extras.containsKey(DocumentsContract.EXTRA_ERROR) -> Raw.UNKNOWN
                it.count > 0 -> Raw.PRESENT
                extras != null && extras.containsKey(DocumentsContract.EXTRA_LOADING) -> Raw.UNKNOWN
                else -> Raw.EMPTY
            }
        }
    } catch (e: java.io.FileNotFoundException) {
        Raw.EMPTY
    } catch (e: Exception) {
        Raw.UNKNOWN
    }
}
