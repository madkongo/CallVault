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
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines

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
 * What the recorder saw of Wireless debugging while the app was not watching (BabApps #454, G04-A rounds 6-7). The recorder writes FACTS; this reads them, in order, at every
 * watch registration, BEFORE any gap decision, and feeds the changes the app's own watch did not see ([WdWatchIntervals]) through [WdAttribution.decide], the same rule table the
 * live handler uses.
 *
 * Coverage is PROVEN or the answer is "ask". A recorder that cannot be read, a hole in the sequence (a rotated-away range, a dropped or torn line, an unfinished page), a START or
 * BREAK record in the stretch, a value that is not 0 or 1, a copy gone stale, or a last recorded value that differs from the value read now (the event itself may have killed the
 * recorder before it recorded) all give [Coverage.UNKNOWN] / [Coverage.BREAK].
 * The cursor moves only through [commit], AFTER the replay has been applied.
 */
object WdDaemonRecords {

    private const val TAG = "CV:WdDaemon"
    private const val KEY_BOOT = "wdd_cursor_boot"
    private const val KEY_SEQ = "wdd_cursor_seq"
    private const val BINDER_CAP_MS = 3_000L
    private const val MAX_PAGES = 8

    /** A copy of the ring older than a heartbeat and a margin, with no recorder up, means the recorder is not writing any more. */
    const val STALE_COPY_MS = 17 * 60 * 1000L

    /** A crash reboot is Android's boot reset only when the recorder's newest record is this close to the boot start. */
    const val REBOOT_PROOF_MS = 2 * 60 * 1000L

    enum class Coverage { COVERED, UNKNOWN, BREAK }

    /** [records] of any boot, [lastSeq] the recorder's newest sequence number, [truncated] when a page could not be completed, [unparseable] lines that are no record. */
    class Fetched(
        val records: List<WdWatchRecord>, val lastSeq: Long, val viaFile: Boolean, val truncated: Boolean = false, val unparseable: Int = 0,
        /** The copy's last line was a write in progress and was skipped (not counted as unparseable). */
        val tornTail: Boolean = false,
    )

    /** What the recorder (or its external copy) holds after [afterSeq] of [boot], or null when neither can be read. */
    fun interface Source { fun fetch(context: Context, boot: Int, afterSeq: Long): Fetched? }

    class Outcome(val coverage: Coverage, val unseenChanges: List<WdWatchRecord>, val newCursor: Long? = null, val boot: Int = -1)

    val live = Source { context, boot, after -> fromBinder(context, boot, after) ?: fromFile(context) }

    /** Tests only: stands in for the recorder and its copy. */
    @Volatile internal var override: Source? = null

    private fun current(): Source = override ?: live

    /** Pages of at most 64 records until the recorder's newest sequence number is reached; a page that does not advance, or too many pages, is a truncation. */
    private fun fromBinder(context: Context, boot: Int, after: Long): Fetched? {
        val recorder = RecorderConnection.service?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) } ?: return null
        var cursor = after
        val all = ArrayList<WdWatchRecord>()
        var lastSeq = -1L
        var bad = 0
        repeat(MAX_PAGES) {
            val answer = when (val r = BoundedCall.run(BoundedName.WD_RECORDS, BINDER_CAP_MS) { recorder.wdWatchSince(boot, cursor) }) {
                is BoundedResult.Done -> r.value
                else -> null
            }
            val header = WdWatchRecord.parseHeader(answer?.firstOrNull()) ?: return null // null or empty: an older recorder
            lastSeq = header.lastSeq
            // A recorder that does not know its boot yet cannot vouch for what it holds: a break, never covered.
            if (header.boot < 0) return Fetched(all, lastSeq, viaFile = false, truncated = true, unparseable = bad)
            val page = answer!!.drop(1).map { WdWatchRecord.parse(it) }
            bad += page.count { it == null }
            val rows = page.filterNotNull()
            all += rows
            val reached = rows.maxOfOrNull { it.seq } ?: return Fetched(all, lastSeq, viaFile = false, unparseable = bad)
            if (reached >= lastSeq) return Fetched(all, lastSeq, viaFile = false, unparseable = bad)
            if (reached <= cursor) return Fetched(all, lastSeq, viaFile = false, truncated = true, unparseable = bad)
            cursor = reached
        }
        return Fetched(all, lastSeq, viaFile = false, truncated = true, unparseable = bad)
    }

    /** The copy in the app's own external files folder, which the app can read with no recorder up (measured on the OP9, 2026-11-26). */
    private fun fromFile(context: Context): Fetched? {
        val dir = runCatching { context.getExternalFilesDir(null) }.getOrNull() ?: return null
        val older = runCatching { File(dir, "${WdWatchLog.FILE_NAME}.1").readLines() }.getOrDefault(emptyList())
        val newest = runCatching { File(dir, WdWatchLog.FILE_NAME).readLines() }.getOrDefault(emptyList())
        return parseCopyLines(older, newest)
    }

    /**
     * The copy's lines to records. A torn LAST line of the newest file is a write caught in the act: skipped, not a break (R7-L3b). A bad line anywhere
     * else still counts as unparseable, and a record lost in the middle is also caught by the sequence check.
     */
    internal fun parseCopyLines(older: List<String>, newest: List<String>): Fetched? {
        val newestLines = newest.filter { it.isNotBlank() }
        val tornTail = newestLines.lastOrNull()?.takeIf { WdWatchRecord.parse(it) == null }
        val lines = older.filter { it.isNotBlank() } + (if (tornTail != null) newestLines.dropLast(1) else newestLines)
        val rows = lines.mapNotNull { WdWatchRecord.parse(it) }
        if (rows.isEmpty()) return null
        return Fetched(rows, rows.maxOf { it.seq }, viaFile = true, unparseable = lines.size - rows.size, tornTail = tornTail != null)
    }

    private fun bootCount(context: Context): Int = runCatching { Settings.Global.getInt(context.contentResolver, "boot_count", -1) }.getOrDefault(-1)

    private fun prefs(context: Context) = AdbWriteBlockStore.prefs(context)

    /** Sequence numbers [from]..[to] all present, once each, in order. */
    private fun contiguous(rows: List<WdWatchRecord>, from: Long, to: Long): Boolean =
        rows.size.toLong() == to - from + 1 && rows.withIndex().all { (i, r) -> r.seq == from + i }

    /**
     * Reads the records of this boot after the cursor and judges coverage. [currentValue] is the value read NOW (1, 0), or null when it could not be read. The cursor is NOT moved
     * here: the caller applies the replay and then calls [commit]. The first read of a boot (no cursor for it) starts at that boot's first START, the natural start of coverage.
     */
    fun consume(context: Context, currentValue: Int?, source: Source = current(), nowMs: Long = System.currentTimeMillis()): Outcome {
        val app = context.applicationContext
        val boot = bootCount(app)
        if (boot < 0) return Outcome(Coverage.UNKNOWN, emptyList()).also { logCoverage(app, it, SafeLine.of(WdLines.WDR_WHY_BOOT_COUNT)) }
        val p = prefs(app)
        val hasCursor = p.getInt(KEY_BOOT, Int.MIN_VALUE) == boot && p.contains(KEY_SEQ)
        val cursor = if (hasCursor) p.getLong(KEY_SEQ, 0L) else 0L
        val got = runCatching { source.fetch(app, boot, cursor) }.getOrNull()
            ?: return Outcome(Coverage.UNKNOWN, emptyList()).also { logCoverage(app, it, SafeLine.of(WdLines.WDR_WHY_NO_SOURCE)) }
        if (got.tornTail) {
            val torn = SafeLine.of(WdLines.WDR_TORN_TAIL)
            AppLogger.i(TAG, torn.render())
            runCatching { TransportTimeline.event(app, torn) }
        }
        val thisBoot = got.records.filter { it.boot == boot }.sortedBy { it.seq }.distinctBy { it.seq }
        if (thisBoot.isEmpty()) return Outcome(Coverage.UNKNOWN, emptyList()).also { logCoverage(app, it, SafeLine.of(WdLines.WDR_WHY_NO_BOOT_RECORD)) }
        val base = if (hasCursor) cursor else thisBoot.firstOrNull { it.kind == WdWatchRecord.Kind.START }?.seq
            ?: return Outcome(Coverage.UNKNOWN, emptyList()).also { logCoverage(app, it, SafeLine.of(WdLines.WDR_WHY_NO_START)) }
        val stretch = thisBoot.filter { it.seq > base }
        val lastSeq = thisBoot.last().seq
        val why = when {
            got.truncated -> SafeLine.of(WdLines.WDR_WHY_TRUNCATED)
            got.unparseable > 0 -> SafeLine.of(WdLines.WDR_WHY_UNPARSEABLE, Arg.count(got.unparseable))
            lastSeq < base -> SafeLine.of(WdLines.WDR_WHY_BACKWARDS)
            // A hole anywhere between the cursor and the newest record: rotated away, dropped, torn.
            stretch.isEmpty() && got.lastSeq != base -> SafeLine.of(WdLines.WDR_WHY_NEWER_NOT_RETURNED)
            stretch.isNotEmpty() && !contiguous(stretch, base + 1, lastSeq) -> SafeLine.of(WdLines.WDR_WHY_HOLE, Arg.seq(base.toInt()))
            stretch.isNotEmpty() && lastSeq != got.lastSeq && !got.viaFile -> SafeLine.of(WdLines.WDR_WHY_ENDS_EARLY)
            stretch.any { it.kind == WdWatchRecord.Kind.START } -> SafeLine.of(WdLines.WDR_WHY_RESTARTED)
            stretch.any { it.kind == WdWatchRecord.Kind.BREAK } -> SafeLine.of(WdLines.WDR_WHY_BREAK)
            thisBoot.any { it.value !in 0..1 } -> SafeLine.of(WdLines.WDR_WHY_INVALID_VALUE)
            got.viaFile && nowMs - thisBoot.last().wallAt > STALE_COPY_MS -> SafeLine.of(WdLines.WDR_WHY_STALE_COPY)
            else -> null
        }
        if (why != null) return Outcome(Coverage.BREAK, emptyList(), newCursor = lastSeq, boot = boot).also { logCoverage(app, it, why) }
        // The event itself can kill the recorder before it records it: a recent record proves the recorder was alive THEN. The last recorded value must equal the value now.
        val recorded = thisBoot.last().value
        if (currentValue == null) return Outcome(Coverage.UNKNOWN, emptyList()).also { logCoverage(app, it, SafeLine.of(WdLines.WDR_WHY_VALUE_UNREADABLE)) }
        if (recorded != currentValue) return Outcome(Coverage.BREAK, emptyList(), newCursor = lastSeq, boot = boot).also { logCoverage(app, it, SafeLine.of(WdLines.WDR_WHY_VALUE_DIFFERS)) }
        val unseen = stretch.filter { it.kind == WdWatchRecord.Kind.CHANGE && !WdWatchIntervals.watchedAt(app, it.wallAt) }
        return Outcome(Coverage.COVERED, unseen, newCursor = lastSeq, boot = boot).also { logCoverage(app, it, SafeLine.of(WdLines.WDR_WHY_COVERED, Arg.count(thisBoot.size), Arg.count(stretch.size), Arg.flag(got.viaFile))) }
    }

    /** Moves the cursor past what [outcome] covered. Called AFTER the replay is applied: a death in between replays it again, it never loses it. */
    fun commit(context: Context, outcome: Outcome) {
        val seq = outcome.newCursor ?: return
        if (outcome.boot < 0) return
        prefs(context.applicationContext).edit().putInt(KEY_BOOT, outcome.boot).putLong(KEY_SEQ, seq).commit()
    }

    private fun logCoverage(app: Context, o: Outcome, why: SafeLine) {
        val line = SafeLine.of(WdLines.WDR_COVERAGE, Arg.code(o.coverage), Arg.count(o.unseenChanges.size), Arg.line(why))
        AppLogger.i(TAG, line.render())
        runCatching { TransportTimeline.event(app, line) }
    }

    /** The recorder's newest records of any boot, oldest last; null when unreadable. For the reboot branch. */
    fun readAll(context: Context, source: Source = current()): Fetched? = runCatching { source.fetch(context.applicationContext, -1, 0L) }.getOrNull()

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
