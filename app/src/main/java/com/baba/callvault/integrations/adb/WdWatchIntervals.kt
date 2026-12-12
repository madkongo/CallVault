/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context

/**
 * The stretches in which the app's own Wireless-debugging watch was RUNNING, as durable wall-time marks (BabApps #454, G04-A round 7): a start mark when the watch registers,
 * a mark on every keep-alive tick (the same 5-minute throttle as the alive mark), and an end mark on a clean stop. An interval with no end is closed at its LAST MARK, never left open:
 * a change after the last mark of a watch that died may or may not have been seen live, so it is replayed (a repeat of what the live handler did is harmless; a miss is not).
 * The recorder's records outside these intervals are the changes the app was not watching for, whether its process was dead or only its watch was stopped.
 */
object WdWatchIntervals {
    private const val KEY = "wdw_intervals"
    private const val KEEP = 8
    /** The recorder stamps a change when its poll sees it, up to one poll after it happened. */
    private const val SLACK_MS = 6_000L

    data class Interval(val start: Long, val lastMark: Long, val end: Long) {
        /** Where the app's watch is known to have been running until. */
        val closedAt: Long get() = if (end > 0) end else lastMark
    }

    private fun encode(l: List<Interval>) = l.joinToString(";") { "${it.start},${it.lastMark},${it.end}" }

    fun parse(s: String?): List<Interval> = s.orEmpty().split(';').mapNotNull { e ->
        val p = e.split(',')
        if (p.size != 3) null else runCatching { Interval(p[0].toLong(), p[1].toLong(), p[2].toLong()) }.getOrNull()
    }

    private fun load(context: Context) = parse(AdbWriteBlockStore.prefs(context).getString(KEY, null))
    private fun save(context: Context, l: List<Interval>) { AdbWriteBlockStore.prefs(context).edit().putString(KEY, encode(l.takeLast(KEEP))).commit() }

    /** The watch registered at [wallMs]: an earlier interval still open (the process died) is closed at its last mark first. */
    fun start(context: Context, wallMs: Long = System.currentTimeMillis()) = synchronized(this) {
        val l = load(context).map { if (it.end == 0L) it.copy(end = it.lastMark) else it }
        save(context, l + Interval(wallMs, wallMs, 0L))
    }

    /** The watch is alive at [wallMs]. */
    fun mark(context: Context, wallMs: Long = System.currentTimeMillis()) = synchronized(this) {
        val l = load(context)
        val open = l.lastOrNull()?.takeIf { it.end == 0L } ?: return
        save(context, l.dropLast(1) + open.copy(lastMark = maxOf(open.lastMark, wallMs)))
    }

    /** The watch stopped cleanly at [wallMs]. */
    fun end(context: Context, wallMs: Long = System.currentTimeMillis()) = synchronized(this) {
        val l = load(context)
        val open = l.lastOrNull()?.takeIf { it.end == 0L } ?: return
        save(context, l.dropLast(1) + open.copy(lastMark = maxOf(open.lastMark, wallMs), end = wallMs))
    }

    /** True when the app's watch was running at [wallMs] (so it saw a change then itself). With nothing recorded: false, which replays. */
    fun watchedAt(context: Context, wallMs: Long): Boolean =
        load(context).any { wallMs >= it.start - SLACK_MS && wallMs <= it.closedAt + SLACK_MS }
}
