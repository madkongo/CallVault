/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.callwatch

import com.baba.callvault.server.StaleDaemonClearing
import com.baba.callvault.server.StaleDaemonPolicy
import java.io.File
import java.nio.file.Files

/**
 * The call watch's files on disk (design §5.6, §5.7): a spare or a held call is `<stem>.audio`, `<stem>.journal` and `<stem>.facts` in one folder.
 * Pure file work, so the rules (never write over a held call, count what could not be deleted, which spare a recorder still holds) are
 * tested on plain folders.
 */
object CallWatchDisk {
    /**
     * Every part of one call, audio first: the recorder's three files, the AAC journal once it is named for publishing (`audio.cvj`, fix
     * round 2 N2), and the trim's cut and marker (§7(a)). Hold, delete and leftover removal carry them all.
     */
    val PARTS = listOf("audio", "journal", "facts", "audio.cvj", "cut", "trim")

    fun parts(dir: File, stem: String): List<File> = PARTS.map { File(dir, "$stem.$it") }

    /** The stems in [dir] that have audio (a recording, possibly empty). */
    fun audioStems(dir: File): List<String> =
        dir.listFiles().orEmpty().filter { it.name.endsWith(".audio") }.map { it.name.removeSuffix(".audio") }.sorted()

    /** How many of [files] are still on disk, read after a delete: a part that could not be deleted is counted and logged, never ignored. */
    fun remaining(files: List<File>): Int = files.count { it.exists() }

    /**
     * Moves one call's parts ([src], audio first) into [dir] under one stem, never over a file already there (review sf: renameTo over a
     * held call of the same name lost it): a taken stem gets a fresh suffix for every part. False when any part could not be moved.
     */
    fun moveInto(src: List<File>, dir: File): Boolean {
        if (!dir.isDirectory && !dir.mkdirs()) return false
        val stem = src.firstOrNull()?.name?.substringBefore('.') ?: return true
        var target = stem
        while (src.any { File(dir, "$target.${it.name.substringAfter('.')}").exists() }) {
            target = stem + "_" + java.lang.Long.toHexString(java.security.SecureRandom().nextLong() and 0xffffffL)
        }
        return src.all { f -> runCatching { Files.move(f.toPath(), File(dir, "$target.${f.name.substringAfter('.')}").toPath()) }.isSuccess }
    }

    /** Held calls: one per stem with audio. */
    fun heldCount(heldDir: File): Int = audioStems(heldDir).size

    /**
     * What the spare folder says about a recorder still capturing a watch call (review H3, fix round 2 N1), for the stale-daemon clear: a
     * spare whose audio is being written is a live watch capture, unless its facts say it started more than [MAX_LIVE_MS] ago (the watch's
     * own 4 h cap has passed, so that writer is not the watch any more). The live spares' writer pids come from their facts. A spare that is
     * not growing (ENDED, or a dead recorder's) and an empty spare spare nobody. [reread] gives the audio's size a moment later (only asked
     * when the first read cannot settle it).
     */
    fun watchSpares(spareDir: File, nowMs: Long, reread: (File) -> Long): StaleDaemonClearing.WatchSpares {
        var live = false
        val pids = mutableSetOf<Int>()
        audioStems(spareDir).forEach { stem ->
            val audio = File(spareDir, "$stem.audio")
            val before = audio.length()
            if (before <= 0L) return@forEach
            val age = nowMs - audio.lastModified()
            val after = if (age in 0..StaleDaemonPolicy.FRESH_WRITE_MS || age > StaleDaemonPolicy.STALE_SESSION_MS) null else reread(audio)
            if (!StaleDaemonPolicy.isGrowing(age, before, after)) return@forEach
            val facts = readFacts(File(spareDir, "$stem.facts"))
            val startWall = fact(facts, "start_wall")?.toLongOrNull()
            if (startWall != null && nowMs - startWall > MAX_LIVE_MS) return@forEach
            live = true
            fact(facts, "host_pid")?.toIntOrNull()?.let { pids += it }
        }
        return StaleDaemonClearing.WatchSpares(live, pids)
    }

    /** A live watch capture older than this is past the watch's own 4 h cap (plus slack for the stop): never spared for it. */
    val MAX_LIVE_MS = com.baba.callvault.server.callwatch.CarrierEndRule.MAX_LEN_MS + 5 * 60_000L

    private fun readFacts(facts: File): String? = runCatching { facts.readText().take(MAX_FACTS) }.getOrNull()

    /** One `key=value` of a facts line (`v=1;k=v;...`): digits only (1 to 19), as every fact read here is a number; else null. */
    fun fact(text: String?, key: String): String? =
        text?.lineSequence()?.firstOrNull()?.split(';')?.firstOrNull { it.substringBefore('=') == key }?.substringAfter('=', "")
            ?.trim()?.takeIf { v -> v.length in 1..19 && v.all { it in '0'..'9' } }

    const val MAX_FACTS = 4_096
}
