/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

/**
 * The system report's log lines as they may leave the phone (G12-B, design W3-G12 §3.9):
 * - OUR lines ([LogUid.isOurs]) keep their message, through the export redactor;
 * - every other line keeps its time, pid, tid and level, and its message becomes a typed template
 *   ([SystemLineTemplates]) or, failing that, a skeleton ([LineSkeleton]); its uid is not printed;
 * - a tag outside SystemLogFilter's fixed lists is printed as `[tag]` and counted as `other`;
 * - CONSECUTIVE skeleton lines with the same tag and skeleton are printed once, at the first, with `×n, first-last`
 *   (a different line in between starts a new run, so the order of events is kept);
 * - a skeleton error withholds the message (fail closed) and is counted.
 *
 * Pids SELECT the system lines about our processes (SystemLogFilter.select), but a selected line is never trusted: it
 * is ours only by [LogUid.isOurs].
 */
class SystemLineRender(
    private val shaper: LineShaper,
    private val clean: (String) -> String,
    private val appUid: Int,
    private val ourPids: Set<Int>,
    private val stripUid: Boolean = false,
) {

    /** The printed lines and the header lines (the `ours by:` line is the collector's). */
    data class Out(val lines: List<String>, val header: String)

    private class Run(val key: Pair<String, String>, val index: Int, val firstTime: String, var lastTime: String, var count: Int)

    fun render(raw: List<String>): Out {
        val out = ArrayList<String>(raw.size)
        val runs = ArrayList<Run>()
        val families = HashSet<Pair<String, String>>()
        var current: Run? = null
        val perTag = LinkedHashMap<String, Int>()
        var skeletonLines = 0
        var other = 0
        var withheld = 0
        var templated = 0
        for (original in raw) {
            val line = if (stripUid) SystemLogFilter.stripUidColumn(original) else original
            val parts = SystemLogFilter.partsOf(line)
            if (parts == null) {
                current = null
                // Not a log line's shape (a continuation, a marker): nothing of it is known, so nothing of it is printed.
                other++
                out += "[line withheld: not a log line]"
                continue
            }
            val (ours, _) = LogUid.isOurs(parts.tag, parts.pid, parts.uid, appUid, ourPids)
            if (ours) {
                current = null
                out += clean(line)
                continue
            }
            val listed = SystemLogFilter.isListedTag(parts.tag)
            val shownTag = if (listed) parts.tag else TAG_PLACEHOLDER
            val head = "${parts.stamp}  ${parts.pid}  ${parts.tid} ${parts.level} $shownTag: "
            val message = try {
                clean(parts.message)
            } catch (_: Exception) {
                null
            }
            val templ = message?.let { m ->
                runCatching { SystemLineTemplates.rebuild(parts.tag, parts.message, { tail -> shaper.of(parts.tag, clean(tail)) }, clean) }.getOrNull()
            }
            if (templ != null) {
                current = null
                templated++
                out += head + templ
                continue
            }
            val shape = message?.let { m -> runCatching { shaper.of(parts.tag, m) }.getOrNull() }
            if (shape == null) {
                current = null
                withheld++
                out += head + LineSkeleton.WITHHELD
                continue
            }
            skeletonLines++
            if (listed) perTag.merge(parts.tag, 1, Int::plus) else other++
            val key = shownTag to shape
            val time = parts.stamp.substringAfter(' ').substringBefore('.')
            families += key
            val open = current
            if (open != null && open.key == key) {
                open.count++
                open.lastTime = time
            } else {
                val run = Run(key, out.size, time, time, 1)
                runs += run
                current = run
                out += head + shape
            }
        }
        for (r in runs) {
            if (r.count > 1) out[r.index] = out[r.index] + " ×${r.count}, ${r.firstTime}-${r.lastTime}"
        }
        val tags = (perTag.map { (t, n) -> "$t: $n" } + "other: $other").joinToString(", ")
        val header = "skeletons: $skeletonLines lines in ${families.size} families; per tag: $tags\n" +
            "typed by template: $templated; withheld (skeleton error): $withheld"
        return Out(out, header)
    }

    companion object {
        const val TAG_PLACEHOLDER = "[tag]"
    }
}
