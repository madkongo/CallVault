/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

/** One active recording as the audio service reports it: who holds it and which session. */
internal data class RecordingConfigFact(val uid: Int, val pid: Int?, val sessionId: Int, val source: Int?)

/** Why a microphone op survived [StrayReleaseReport]'s release; decides whether a fresh recorder process can help. */
enum class StuckCause {
    /** A capture of ours is still live after the release: the release did not take. A fresh process is needed. */
    OURS_STILL_LIVE,

    /** A capture of our own process we had no handle for. A fresh process is needed. */
    OURS_UNTRACKED,

    /** No capture of ours exists but the op still runs: the CBLK_INVALID orphan. Only the process ending clears it. */
    ORPHAN,

    /** Another process of the recorder's uid holds a capture. Ending our process cannot help. */
    OTHER_SHELL,

    /** The audio service could not say. Treated like an orphan: a fresh process is the only thing left to try. */
    UNKNOWN,
}

/**
 * What the recorder did when asked to release stray captures, and what it saw before and after. Crosses the binder as one
 * line ([encode]/[decode]) so the app can log it in its always-on log (the recorder's own log does not reach a report).
 */
internal data class StrayReleaseReport(
    val hostUid: Int,
    val hostPid: Int,
    val refusedBecause: String?,
    val ownSessionIds: Set<Int>,
    val released: List<ReleasedCapture>,
    val scrcpyKilled: Int,
    val before: List<RecordingConfigFact>?,
    val after: List<RecordingConfigFact>?,
    /** What was done to the daemon's held handoff record (with its age), or null when none was held. */
    val handoffReleased: String? = null,
) {
    /** Why the op can still be running after the release, from what the audio service listed afterwards. */
    fun cause(): StuckCause {
        val left = after ?: return StuckCause.UNKNOWN
        if (left.any { it.sessionId in ownSessionIds }) return StuckCause.OURS_STILL_LIVE
        val sameUid = left.filter { it.uid == hostUid }
        if (sameUid.any { it.pid == hostPid }) return StuckCause.OURS_UNTRACKED
        if (sameUid.isNotEmpty()) return StuckCause.OTHER_SHELL
        return StuckCause.ORPHAN
    }

    /** One line, no line breaks, no ';' ',' '|' ':' '=' inside a value: see [decode]. */
    fun encode(): String = listOf(
        "v=$VERSION",
        "host=$hostUid/$hostPid",
        "refused=${clean(refusedBecause.orEmpty())}",
        "own=${ownSessionIds.joinToString(",")}",
        "rel=" + released.joinToString("|") { listOf(clean(it.label), it.sessionId, it.wasStarted, clean(it.error.orEmpty())).joinToString(":") },
        "kill=$scrcpyKilled",
        "before=${encodeConfigs(before)}",
        "after=${encodeConfigs(after)}",
        "ho=${clean(handoffReleased.orEmpty())}",
    ).joinToString(";")

    /** One readable line for the log. */
    fun describe(): String {
        val rel = if (released.isEmpty()) "nothing" else released.joinToString { "${it.label}(session=${it.sessionId}${if (it.wasStarted) ", was started" else ""}${it.error?.let { e -> ", error=$e" } ?: ""})" }
        return "recorder pid=$hostPid uid=$hostUid" +
            (refusedBecause?.let { " refused: $it;" } ?: "") +
            (handoffReleased?.let { " released the $it;" } ?: "") +
            " released $rel; scrcpy children killed=$scrcpyKilled; own sessions=$ownSessionIds;" +
            " recordings before=${describeConfigs(before)} after=${describeConfigs(after)}"
    }

    companion object {
        private const val VERSION = 1

        private fun clean(value: String) = value.replace(Regex("[;,|:=\\r\\n]"), "_")

        private fun encodeConfigs(list: List<RecordingConfigFact>?): String =
            list?.joinToString("|") { "${it.uid}:${it.pid ?: -1}:${it.sessionId}:${it.source ?: -1}" } ?: "?"

        private fun describeConfigs(list: List<RecordingConfigFact>?): String =
            if (list == null) "unreadable"
            else if (list.isEmpty()) "none"
            else list.joinToString { "[uid=${it.uid} pid=${it.pid ?: "?"} session=${it.sessionId} source=${it.source ?: "?"}]" }

        private fun decodeConfigs(text: String): List<RecordingConfigFact>? {
            if (text == "?") return null
            if (text.isEmpty()) return emptyList()
            return text.split("|").map { part ->
                val f = part.split(":")
                RecordingConfigFact(f[0].toInt(), f[1].toInt().takeIf { it >= 0 }, f[2].toInt(), f[3].toInt().takeIf { it >= 0 })
            }
        }

        fun decode(line: String?): StrayReleaseReport? {
            if (line.isNullOrBlank()) return null
            return runCatching {
                val kv = line.split(";").associate { it.substringBefore("=") to it.substringAfter("=", "") }
                if (kv["v"] != VERSION.toString()) return null
                val (uid, pid) = kv.getValue("host").split("/").map { it.toInt() }
                StrayReleaseReport(
                    hostUid = uid,
                    hostPid = pid,
                    refusedBecause = kv.getValue("refused").ifEmpty { null },
                    ownSessionIds = kv.getValue("own").split(",").filter { it.isNotEmpty() }.map { it.toInt() }.toSet(),
                    released = kv.getValue("rel").split("|").filter { it.isNotEmpty() }.map {
                        val f = it.split(":")
                        ReleasedCapture(f[0], f[1].toInt(), f[2].toBoolean(), f[3].ifEmpty { null })
                    },
                    scrcpyKilled = kv.getValue("kill").toInt(),
                    before = decodeConfigs(kv.getValue("before")),
                    after = decodeConfigs(kv.getValue("after")),
                    handoffReleased = kv["ho"]?.ifEmpty { null },
                )
            }.getOrNull()
        }
    }
}
