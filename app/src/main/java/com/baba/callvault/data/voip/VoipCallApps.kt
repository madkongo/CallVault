/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.voip

import android.content.Context
import com.baba.callvault.utils.DurablePrefs

/**
 * Which packages are calling apps (G03-C, design W2-G03 §4.1), in two sets with different powers.
 *
 * **Proven calling apps** ([standing] is not [Standing.NONE]) are the only apps that get a normal-mode START or the "Ask me"
 * prompt: the package declares Telecom (rule 1, gated by a live Telecom call, see [Standing.TELECOM_ONLY]), it is on
 * [MEASURED_NORMAL_MODE_APPS] (rule 4) or the user marked it (rule 5).
 *
 * **Used for calls on this phone** ([isProtected]) is the proven set plus the packages that were the CONFIRMED identity of a
 * recorded call (`seen`) and the one-time seed. It only groups an app under "Calling apps" and protects it from "Turn all
 * off". It never grants a start or a prompt: the AI voice chats (#427) are recorded today through IN_COMMUNICATION, get
 * `seen`, and that must not change what they do in normal mode.
 *
 * The device-local part (`seen`, the seed, the quiet "voice audio seen" counts) lives here; the user's marks are the exported
 * setting `voip_user_call_apps`. Reads are cheap; every write is a commit off the main thread.
 */
@DurablePrefs(offMain = "the owners lookup thread (cv-voip-owners), the identity job and the app list's IO load")
object VoipCallApps {

    /**
     * Rule 4: apps whose normal-mode calls a field log measured. Each entry cites that log: LINE, BabApps item 108 (POCO F8 Ultra,
     * a call-voice player and recording live for 15 s with the mode NORMAL). Removed only when a phone with the app shows that
     * rule 1 covers it. Applied whenever the app is installed, so a fresh install with LINE starts exactly as 2.5.1 did.
     */
    val MEASURED_NORMAL_MODE_APPS: Set<String> = setOf("jp.naver.line.android")

    /** What a package may start in normal mode. */
    enum class Standing {
        /** Nothing: not a proven calling app (also: seen only, or seeded). */
        NONE,

        /** Rule 4 or 5: starts, no Telecom call needed. */
        UNGATED,

        /** Rule 1 alone: starts only with a live Telecom call of its own (an unreadable Telecom leads to a start). */
        TELECOM_ONLY,
    }

    fun standing(pkg: String, declaresTelecom: Boolean, userMarked: Set<String>): Standing = when {
        pkg in MEASURED_NORMAL_MODE_APPS || pkg in userMarked -> Standing.UNGATED
        declaresTelecom -> Standing.TELECOM_ONLY
        else -> Standing.NONE
    }

    /** Grouped under "Calling apps" and kept out of "Turn all off". */
    fun isProtected(standing: Standing, pkg: String, seen: Set<String>, seeds: Set<String>): Boolean =
        standing != Standing.NONE || pkg in seen || pkg in seeds

    /** The quiet surface: voice audio of a package that is no calling app, seen [count] times, last at [lastMs]. */
    data class PairSeen(val pkg: String, val count: Int, val lastMs: Long)

    private const val VOIP_MARKER = "_voip-"

    /** The app label in a recording's name (`{date}_voip-{App}[_{caller}]...`), or null when the name has none. */
    fun labelOfName(displayName: String): String? {
        val at = displayName.indexOf(VOIP_MARKER)
        if (at < 0) return null
        val rest = displayName.substring(at + VOIP_MARKER.length)
        return rest.takeWhile { it != '_' && it != '.' }.trim().takeIf { it.isNotEmpty() }
    }

    /**
     * The one-time seed (design §4.1 rule 3): the packages behind this phone's `_voip-<Label>` recordings, matched by label
     * (case-insensitive) and only when EXACTLY ONE installed package has that label. Two apps with one label, or none, seed nothing.
     */
    fun seedPackages(recordingNames: Collection<String>, installedLabels: Map<String, List<String>>): Set<String> {
        val byLower = installedLabels.entries.groupBy({ it.key.lowercase() }, { it.value }).mapValues { (_, lists) -> lists.flatten().distinct() }
        return recordingNames.mapNotNull { labelOfName(it) }.distinct()
            .mapNotNull { label -> byLower[label.lowercase()]?.singleOrNull() }.toSet()
    }

    // ---- the device-local store ----

    private const val PREFS = "voip_call_apps"
    private const val KEY_SEEN = "seen"
    private const val KEY_SEEDS = "seeds"
    private const val KEY_SEEDED = "seeded"
    private const val KEY_PAIRS = "pairs_seen"
    private const val KEY_LINE_DAY = "pair_line_day"
    private const val DAY_MS = 24L * 60 * 60 * 1000

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun seen(context: Context): Set<String> = prefs(context).getStringSet(KEY_SEEN, emptySet()).orEmpty().toSet()

    fun seeds(context: Context): Set<String> = prefs(context).getStringSet(KEY_SEEDS, emptySet()).orEmpty().toSet()

    fun seeded(context: Context): Boolean = prefs(context).getBoolean(KEY_SEEDED, false)

    /**
     * The package to note as seen for a call just recorded (design W2-G03 §4.1 rule 2): its CONFIRMED identity, and only for an
     * IN_COMMUNICATION call. A normal-mode call is never noted (it comes from the audio pair, which is no proof of a calling app).
     */
    fun seenCandidate(viaNormalMode: Boolean, confirmed: Boolean, pkg: String?): String? = pkg?.takeIf { confirmed && !viaNormalMode }

    /** [pkg] was the CONFIRMED identity of a recorded IN_COMMUNICATION call. False when the write failed. */
    @Synchronized
    fun noteSeen(context: Context, pkg: String): Boolean {
        val p = prefs(context)
        val now = p.getStringSet(KEY_SEEN, emptySet()).orEmpty()
        if (pkg in now) return true
        return p.edit().putStringSet(KEY_SEEN, now + pkg).commit()
    }

    /** The one-time seed: [packages] join the seeds and the seeded flag is set, in one commit. */
    @Synchronized
    fun saveSeed(context: Context, packages: Set<String>): Boolean {
        val p = prefs(context)
        return p.edit().putStringSet(KEY_SEEDS, p.getStringSet(KEY_SEEDS, emptySet()).orEmpty() + packages).putBoolean(KEY_SEEDED, true).commit()
    }

    /**
     * Voice audio from [pkg] that no rule lets start was seen at [nowMs]. Writes the quiet-surface counter, and answers whether
     * the always-on line should be written: once per package per day (a day = [DAY_MS] of wall clock; a clock set back
     * writes the line again, which is the safe side). False too when the write failed: the line is then written next time.
     */
    @Synchronized
    fun notePairNotCalling(context: Context, pkg: String, nowMs: Long): Boolean {
        val p = prefs(context)
        val pairs = decodePairs(p.getStringSet(KEY_PAIRS, emptySet()).orEmpty())
        val old = pairs.firstOrNull { it.pkg == pkg }
        val updated = pairs.filter { it.pkg != pkg } + PairSeen(pkg, (old?.count ?: 0) + 1, nowMs)
        val days = decodeDays(p.getStringSet(KEY_LINE_DAY, emptySet()).orEmpty())
        val today = nowMs / DAY_MS
        val lineDue = days[pkg] != today
        val ok = p.edit().putStringSet(KEY_PAIRS, encodePairs(updated))
            .putStringSet(KEY_LINE_DAY, encodeDays(days + (pkg to today))).commit()
        return ok && lineDue
    }

    fun pairsSeen(context: Context): List<PairSeen> = decodePairs(prefs(context).getStringSet(KEY_PAIRS, emptySet()).orEmpty())

    /** The user marked [pkg] as a calling app: its quiet-surface row has served its purpose. */
    @Synchronized
    fun clearPairSeen(context: Context, pkg: String): Boolean {
        val p = prefs(context)
        val pairs = decodePairs(p.getStringSet(KEY_PAIRS, emptySet()).orEmpty()).filter { it.pkg != pkg }
        return p.edit().putStringSet(KEY_PAIRS, encodePairs(pairs)).commit()
    }

    /** Drops every package that is no longer installed ([installed] says so), from every set here (M11.6). False when a write failed. */
    @Synchronized
    fun prune(context: Context, installed: (String) -> Boolean): Boolean {
        val p = prefs(context)
        val seen = p.getStringSet(KEY_SEEN, emptySet()).orEmpty().filter(installed).toSet()
        val seeds = p.getStringSet(KEY_SEEDS, emptySet()).orEmpty().filter(installed).toSet()
        val pairs = decodePairs(p.getStringSet(KEY_PAIRS, emptySet()).orEmpty()).filter { installed(it.pkg) }
        val days = decodeDays(p.getStringSet(KEY_LINE_DAY, emptySet()).orEmpty()).filterKeys(installed)
        return p.edit().putStringSet(KEY_SEEN, seen).putStringSet(KEY_SEEDS, seeds)
            .putStringSet(KEY_PAIRS, encodePairs(pairs)).putStringSet(KEY_LINE_DAY, encodeDays(days)).commit()
    }

    /**
     * Drops what no longer applies to a package that is gone, from every per-app set of G03-C (seen, seeds, quiet counts, answer
     * proof). A reinstall starts unseen and unproven (M11.6). [installed] says whether a package is still there. Runs off the main
     * thread (the app list's load, the owners lookup thread). Rule 4 is a constant and never pruned.
     */
    fun pruneGone(context: Context, installed: (String) -> Boolean) {
        prune(context, installed)
        VoipAnswerSignal.prune(context, installed)
    }

    /** Test hook: back to a fresh install. */
    @Synchronized
    fun clearForTest(context: Context) { prefs(context).edit().clear().commit() }

    private fun encodePairs(rows: List<PairSeen>): Set<String> = rows.map { "${it.pkg}|${it.count}|${it.lastMs}" }.toSet()

    private fun decodePairs(raw: Set<String>): List<PairSeen> = raw.mapNotNull { s ->
        val parts = s.split('|')
        val count = parts.getOrNull(1)?.toIntOrNull()
        val at = parts.getOrNull(2)?.toLongOrNull()
        if (parts.size != 3 || count == null || at == null) null else PairSeen(parts[0], count, at)
    }

    private fun encodeDays(days: Map<String, Long>): Set<String> = days.map { "${it.key}|${it.value}" }.toSet()

    private fun decodeDays(raw: Set<String>): Map<String, Long> = raw.mapNotNull { s ->
        val bar = s.lastIndexOf('|')
        val day = if (bar > 0) s.substring(bar + 1).toLongOrNull() else null
        if (day == null) null else s.substring(0, bar) to day
    }.toMap()
}
