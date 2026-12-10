/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

/**
 * Dump key `call_watch`, version 1 (design §5.8): one line of `k=v` fields joined by `;`, calls as `wall:verdict:outcome:sub` joined by `|`.
 * Never a number, a name or the armed policy. [parse] answers null for anything it cannot read in full (unknown version, missing field):
 * an unreadable dump is NOT_COVERED, never "covered".
 */
object CallWatchDump {
    const val KEY = "call_watch"
    const val LOG_KEY = "call_watch_log"
    const val VERSION = 1

    /** The watch's state as the host sees it: LIVE, FAILED(<why>), BROKEN(<why>) or OFF(<why>). */
    data class Read(
        val watch: String,
        val since: Long,
        val regs: String,
        val cell: WatchCell,
        val cellReason: String,
        val armed: Boolean,
        val spares: Int,
        val procVisible: Boolean,
        val api: Int,
        val lock: String,
        val calls: List<Call>,
    ) {
        val isLive: Boolean get() = watch == "LIVE"
    }

    data class Call(val wall: Long, val verdict: String, val outcome: CallWatch.Outcome, val sub: Int?)

    fun encode(watch: String, since: Long, regs: String, api: Int, lock: String, s: CallWatch.Snapshot): String = listOf(
        "v=$VERSION", "watch=${clean(watch)}", "since=$since", "regs=${clean(regs)}", "cell=${s.cell.cell.name}", "cell_why=${clean(s.cell.reason)}",
        "armed=${if (s.armed) 1 else 0}", "spares=${s.spares}", "proc_visible=${if (s.procVisible) "yes" else "no"}",
        "uid_obs=${if (s.uidObserver) "yes" else "no"}", "api=$api", "lock=${clean(lock)}", "switch=${if (s.armed) "on" else "off"}",
        "skips=${s.skips.entries.joinToString(",") { "${clean(it.key)}:${it.value}" }}",
        "calls=${s.records.joinToString("|") { "${it.wall}:${clean(it.verdict)}:${it.outcome.name}:${it.sub ?: "unknown"}" }}",
    ).joinToString(";")

    fun parse(text: String?): Read? {
        if (text.isNullOrBlank()) return null
        val f = text.trim().split(';').mapNotNull { p -> p.indexOf('=').takeIf { it > 0 }?.let { p.substring(0, it) to p.substring(it + 1) } }.toMap()
        if (f["v"]?.toIntOrNull() != VERSION) return null
        return runCatching {
            Read(
                watch = f.getValue("watch"), since = f.getValue("since").toLong(), regs = f.getValue("regs"),
                cell = WatchCell.valueOf(f.getValue("cell")), cellReason = f.getValue("cell_why"), armed = f.getValue("armed") == "1",
                spares = f.getValue("spares").toInt(), procVisible = f.getValue("proc_visible") == "yes", api = f.getValue("api").toInt(),
                lock = f.getValue("lock"), calls = parseCalls(f.getValue("calls")),
            )
        }.getOrNull()
    }

    private fun parseCalls(s: String): List<Call> = if (s.isEmpty()) emptyList() else s.split('|').map { c ->
        val p = c.split(':')
        require(p.size == 4)
        Call(p[0].toLong(), p[1], CallWatch.Outcome.valueOf(p[2]), p[3].toIntOrNull())
    }

    /** Fields never carry the separators; a verdict like `SKIP_CELL(slice1)` keeps its parentheses. */
    private fun clean(s: String) = s.filter { it.isLetterOrDigit() || it in "_()-," }.take(64)
}
