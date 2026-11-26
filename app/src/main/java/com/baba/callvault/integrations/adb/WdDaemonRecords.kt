/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.provider.Settings
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.WdWatchLog
import com.baba.callvault.server.WdWatchRecord
import com.baba.callvault.utils.AppLogger
import java.io.File

/** The app's durable record of its own Wireless-debugging writes, by wall time, so a daemon record of a change we made is never asked about. */
object WdOwnWriteLog {
    private const val KEY = "own_wd_writes"
    private const val KEEP = 16
    private const val MATCH_MS = 15_000L

    fun note(context: Context, value: Int, wallMs: Long = System.currentTimeMillis()) {
        val p = AdbWriteBlockStore.prefs(context)
        val kept = (p.getString(KEY, "").orEmpty().split(',').filter { it.isNotBlank() } + "$wallMs:$value").takeLast(KEEP)
        p.edit().putString(KEY, kept.joinToString(",")).commit()
    }

    /** True when the app wrote [value] within [MATCH_MS] of [wallMs]. */
    fun near(context: Context, wallMs: Long, value: Int): Boolean =
        AdbWriteBlockStore.prefs(context).getString(KEY, "").orEmpty().split(',').mapNotNull { e ->
            val p = e.split(':'); if (p.size == 2) p[0].toLongOrNull()?.let { it to p[1] } else null
        }.any { (at, v) -> v == value.toString() && kotlin.math.abs(at - wallMs) <= MATCH_MS }
}

/**
 * What the recorder saw of Wireless debugging while the app was dead (BabApps #454, G04-A round 6). The recorder writes FACTS; this reads them, in order, at every watch
 * registration, BEFORE any gap decision, and feeds the changes it was not alive for through [WdAttribution.decide], the same rule table the live handler uses.
 *
 * Coverage is proven or the answer is "ask": a recorder that cannot be read (none up, an older one, an unreadable copy), a recorder that restarted inside the stretch
 * (its START record), a sequence that went backwards, or a copy that stopped being updated, all give [Coverage.UNKNOWN] / [Coverage.BREAK].
 */
object WdDaemonRecords {

    private const val TAG = "CV:WdDaemon"
    private const val KEY_BOOT = "wdd_cursor_boot"
    private const val KEY_SEQ = "wdd_cursor_seq"
    private const val BINDER_CAP_MS = 3_000L

    /** A copy of the ring older than a heartbeat and a margin means the recorder is not writing any more. */
    const val STALE_COPY_MS = 17 * 60 * 1000L

    enum class Coverage { COVERED, UNKNOWN, BREAK }

    class Fetched(val records: List<WdWatchRecord>, val lastSeq: Long, val viaFile: Boolean)

    /** What the recorder (or its external copy) holds, or null when neither can be read. */
    fun interface Source { fun fetch(context: Context): Fetched? }

    class Outcome(val coverage: Coverage, val unseenChanges: List<WdWatchRecord>)

    val live = Source { context -> fromBinder(context) ?: fromFile(context) }

    /** Tests only: stands in for the recorder and its copy. */
    @Volatile internal var override: Source? = null

    private fun current(): Source = override ?: live

    private fun fromBinder(context: Context): Fetched? {
        val recorder = RecorderConnection.service?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) } ?: return null
        val answer = when (val r = BoundedCall.run("cv-wd-records", BINDER_CAP_MS) { recorder.wdWatchSince(-1, 0L) }) {
            is BoundedResult.Done -> r.value
            else -> null
        }
        val header = WdWatchRecord.parseHeader(answer?.firstOrNull()) ?: return null // null or empty: an older recorder
        return Fetched(answer!!.drop(1).mapNotNull { WdWatchRecord.parse(it) }, header.lastSeq, viaFile = false)
    }

    /** The copy in the app's own external files folder, which the app can read with no recorder up (measured on the OP9, 2026-11-26). */
    private fun fromFile(context: Context): Fetched? {
        val dir = runCatching { context.getExternalFilesDir(null) }.getOrNull() ?: return null
        val rows = listOf(File(dir, "${WdWatchLog.FILE_NAME}.1"), File(dir, WdWatchLog.FILE_NAME))
            .flatMap { f -> runCatching { f.readLines() }.getOrDefault(emptyList()) }.mapNotNull { WdWatchRecord.parse(it) }
        if (rows.isEmpty()) return null
        return Fetched(rows, rows.maxOf { it.seq }, viaFile = true)
    }

    private fun bootCount(context: Context): Int = runCatching { Settings.Global.getInt(context.contentResolver, "boot_count", -1) }.getOrDefault(-1)

    private fun prefs(context: Context) = AdbWriteBlockStore.prefs(context)

    /**
     * Reads the records of this boot after the cursor, moves the cursor when coverage holds, and returns what the app was not alive for. The first read of a boot
     * (no cursor for it) starts at that boot's first START, which is the natural start of coverage, not a break.
     */
    fun consume(context: Context, source: Source = current(), nowMs: Long = System.currentTimeMillis()): Outcome {
        val app = context.applicationContext
        val got = runCatching { source.fetch(app) }.getOrNull()
            ?: return Outcome(Coverage.UNKNOWN, emptyList()).also { logCoverage(app, it, "no recorder or copy could be read") }
        val boot = bootCount(app)
        val thisBoot = got.records.filter { it.boot == boot }.sortedBy { it.seq }
        val p = prefs(app)
        val hasCursor = p.getInt(KEY_BOOT, Int.MIN_VALUE) == boot && p.contains(KEY_SEQ)
        if (thisBoot.isEmpty()) return Outcome(Coverage.UNKNOWN, emptyList()).also { logCoverage(app, it, "no record of this boot") }
        val cursorSeq = if (hasCursor) p.getLong(KEY_SEQ, 0L) else thisBoot.firstOrNull { it.kind == WdWatchRecord.Kind.START }?.seq ?: 0L
        val lastSeq = thisBoot.last().seq
        val stretch = thisBoot.filter { it.seq > cursorSeq }
        val stale = got.viaFile && nowMs - thisBoot.last().wallAt > STALE_COPY_MS
        val coverage = when {
            hasCursor && lastSeq < cursorSeq -> Coverage.BREAK
            stretch.any { it.kind == WdWatchRecord.Kind.START } -> Coverage.BREAK
            stale -> Coverage.BREAK
            !hasCursor && thisBoot.none { it.kind == WdWatchRecord.Kind.START } -> Coverage.UNKNOWN
            else -> Coverage.COVERED
        }
        if (coverage == Coverage.COVERED || coverage == Coverage.BREAK) p.edit().putInt(KEY_BOOT, boot).putLong(KEY_SEQ, maxOf(lastSeq, 0L)).commit()
        val unseen = if (coverage == Coverage.COVERED) stretch.filter { it.kind == WdWatchRecord.Kind.CHANGE && !it.appAlive } else emptyList()
        return Outcome(coverage, unseen).also { logCoverage(app, it, "records=${thisBoot.size} stretch=${stretch.size} viaFile=${got.viaFile}") }
    }

    private fun logCoverage(app: Context, o: Outcome, why: String) {
        val line = "Wireless debugging recorder records: coverage ${o.coverage}, ${o.unseenChanges.size} change(s) made while the app was not watching ($why)"
        AppLogger.i(TAG, line)
        runCatching { TransportTimeline.event(app, line) }
    }

    /** The recorder's records of this boot as a stand-in for a reboot, newest last; null when unreadable. */
    fun readAll(context: Context, source: Source = current()): Fetched? = runCatching { source.fetch(context.applicationContext) }.getOrNull()

    /**
     * One record's facts as the rule table's inputs. Only what the recorder wrote: no third-party facts (so none are assumed), no Wi-Fi state, no timing.
     * [settingsHashes] are the hashes of the packages that answer the developer-settings intent.
     */
    fun eventOf(context: Context, r: WdWatchRecord): WdEvent = WdEvent(
        value = r.value.coerceIn(0, 1),
        weJustSetIt = r.ours || WdOwnWriteLog.near(context, r.wallAt, r.value),
        duringShutdown = r.shutdown,
    )

    fun evidenceOf(r: WdWatchRecord, settingsHashes: Set<String>): WdEvidence = WdEvidence(
        networkChange = when (r.adbmgr) { "net" -> Probe.YES; "none" -> Probe.NO; else -> Probe.UNAVAILABLE },
        thirdParty = Probe.UNAVAILABLE,
        userSurface = when {
            r.focus == "asleep" -> Probe.NO
            r.focus == "shade" || r.focus in settingsHashes -> Probe.YES
            r.focus == "locked" || r.focus == "na" -> Probe.UNAVAILABLE
            r.focus.startsWith("pkg:") && settingsHashes.isEmpty() -> Probe.UNAVAILABLE
            else -> Probe.NO
        },
    )
}
