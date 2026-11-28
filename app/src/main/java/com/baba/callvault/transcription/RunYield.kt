/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import com.baba.callvault.data.LibraryWords
import com.baba.callvault.server.DebugFaults
import com.baba.callvault.services.recording.CallActivity
import com.baba.callvault.services.recording.CallActivity.AudioModeRead
import com.baba.callvault.services.recording.CallActivity.CallSignals
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.DurablePrefs
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines

/**
 * What a heavy run stands aside for (G10 §4.1, M5): a call, a hot phone, Battery Saver.
 *
 * | Signal | TAP / CLIP | AFTER_CALL / SWEEP / SUMMARY |
 * |---|---|---|
 * | a strong signal `true` (our notice, our VoIP recording, a managed call, Telecom, telephony not idle, a VoIP ring) | CALL | CALL |
 * | audio mode NOT_NORMAL, every readable strong signal `false`, the mode-only episode < 2 h | CALL | CALL |
 * | same, episode ≥ 2 h | not a call; once per episode `audio mode held with no call signal for 2 h; transcription continues` | same |
 * | a strong signal UNREAD on every read of the episode (READ_PHONE_STATE missing, #444) | left out: judged on the readable ones | same |
 * | a strong signal UNREAD now that was READ earlier in the episode | CALL, within the 6 h hard bound | same |
 * | the episode reaches 6 h, however its signals read | not a call; once per episode `audio mode held 6 h with unreadable call signals; transcription continues` | same |
 * | thermal ≥ SEVERE | — | HOT |
 * | Saver on **and** charging READ false | — | SAVER |
 * | every signal that can be unread is UNREAD | not a call; once per run `yield read unread: <signals>` (unknown is not a call, S6) | same |
 *
 * No wait on the mode alone is unbounded: at most 2 h with readable signals, 6 h in any case. A strong `true` is a real call
 * and is never bounded.
 *
 * **For G10-D (the summary ticker):** hold one [Watch] per summary run (`RunYield.Watch(RunKind.SUMMARY)`) and call
 * [Watch.verdict] every 2 s from the existing ticker, off the main thread; a [YieldVerdict.Yield] is
 * `token.interrupt(Interrupt.Yield(reason))`. [verdict] is the one-shot form (a fresh line memory each call). Both read in
 * process only: ≤ 7 binder reads, no spawn, no thread.
 */
internal object RunYield {

    private const val TAG = "CV:RunYield"

    /** The mode-only bound with readable signals (r2 M7). */
    const val MODE_ONLY_MS = 2L * 60 * 60 * 1000

    /** The hard bound, however the signals read (r2 M7). */
    const val HARD_BOUND_MS = 6L * 60 * 60 * 1000

    const val LINE_MODE_2H = "audio mode held with no call signal for 2 h; transcription continues"
    const val LINE_MODE_6H = "audio mode held 6 h with unreadable call signals; transcription continues"

    /** The verdict for a caller outside the transcription package (G10-D). */
    sealed interface YieldVerdict {
        data object Continue : YieldVerdict
        data class Yield(val reason: YieldReason) : YieldVerdict
    }

    /**
     * One mode-only episode (persisted by [EpisodeStore]): when it started, in which boot, and which strong signals were
     * READ at least once during it (the "unreadable here" rule).
     */
    data class Episode(
        val bootCount: Int?,
        val sinceElapsedMs: Long,
        val everRead: Set<String>,
        val told2h: Boolean = false,
        val told6h: Boolean = false,
    )

    data class Decision(
        val reason: YieldReason?,
        /** The episode to store (null = none). */
        val episode: Episode?,
        /** Always-on lines this read owes, each once per episode (2 h, 6 h) or once per run (unread, deduped by [Watch]). */
        val lines: List<SafeLine>,
        /** True when every signal that can be unread was UNREAD. */
        val allUnread: Boolean,
    )

    /** The pure table. [thermal], [saver], [charging] are null when UNREAD; [bootCount] null when unreadable. */
    fun reasonNow(
        kind: RunKind,
        signals: CallSignals,
        thermal: Int?,
        saver: Boolean?,
        charging: Boolean?,
        episode: Episode?,
        bootCount: Int?,
        nowElapsedMs: Long,
    ): Decision {
        val strong = signals.strong
        val lines = mutableListOf<SafeLine>()
        val systemUnread = signals.audioMode == AudioModeRead.UNREAD &&
            signals.managedCall == null && signals.telecomInCall == null && signals.telephonyNotIdle == null
        val allUnread = systemUnread && strong.values.none { it == true }
        if (allUnread) lines += SafeLine.of(LibraryLines.YIELD_READ_UNREAD, unreadNames(signals))

        var nextEpisode: Episode? = episode
        val callReason: YieldReason? = when {
            strong.values.any { it == true } -> { nextEpisode = null; YieldReason.CALL }
            signals.audioMode == AudioModeRead.NORMAL -> { nextEpisode = null; null }
            signals.audioMode == AudioModeRead.UNREAD -> null
            else -> {
                val current = episode?.takeIf { it.bootCount == bootCount && it.sinceElapsedMs <= nowElapsedMs }
                    ?: Episode(bootCount, nowElapsedMs, emptySet())
                val readNow = strong.filterValues { it != null }.keys
                val unreadNowReadEarlier = strong.filterValues { it == null }.keys.any { it in current.everRead }
                var updated = current.copy(everRead = current.everRead + readNow)
                val age = nowElapsedMs - current.sinceElapsedMs
                val reason = when {
                    age >= HARD_BOUND_MS -> {
                        if (!updated.told6h) { lines += SafeLine.of(LibraryLines.YIELD_MODE_6H); updated = updated.copy(told6h = true) }
                        null
                    }
                    unreadNowReadEarlier -> YieldReason.CALL
                    age < MODE_ONLY_MS -> YieldReason.CALL
                    else -> {
                        if (!updated.told2h) { lines += SafeLine.of(LibraryLines.YIELD_MODE_2H); updated = updated.copy(told2h = true) }
                        null
                    }
                }
                nextEpisode = updated
                reason
            }
        }
        val reason = callReason ?: when {
            kind == RunKind.TAP || kind == RunKind.CLIP -> null
            thermal != null && UnattendedRunPolicy.shouldDefer(userRequested = false, thermalStatus = thermal) -> YieldReason.HOT
            saver == true && charging == false -> YieldReason.SAVER
            else -> null
        }
        return Decision(reason, nextEpisode, lines, allUnread)
    }

    private fun unreadNames(signals: CallSignals): Arg = Arg.list(
        (listOf("mode".takeIf { signals.audioMode == AudioModeRead.UNREAD }) + signals.strong.filterValues { it == null }.keys)
            .filterNotNull().map { LibraryWords.signal(it) },
        ListSep.COMMA_TIGHT,
    )

    /**
     * One run's reader: the same table, its "unread" line written once per run. [verdict] reads every signal; with
     * [includeHotSaver] false (the 2 s call poll between pass boundaries) only CALL is asked, so heat and Saver are read at
     * pass boundaries only (§4.1).
     */
    class Watch(private val kind: RunKind) {
        @Volatile private var toldUnread = false

        fun verdict(context: Context, includeHotSaver: Boolean = true): YieldVerdict =
            reason(context, includeHotSaver)?.let { YieldVerdict.Yield(it) } ?: YieldVerdict.Continue

        private fun tell(context: Context, line: SafeLine) {
            CallEndLog.record(context, line)
        }

        fun reason(context: Context, includeHotSaver: Boolean = true): YieldReason? {
            val raw = reader(context, includeHotSaver)
            val reading = raw.copy(signals = withoutStale(context, raw.signals))
            val decision = synchronized(EpisodeStore) {
                val before = EpisodeStore.read(context)
                reasonNow(
                    if (includeHotSaver) kind else RunKind.TAP, reading.signals, reading.thermal, reading.saver,
                    reading.charging, before, reading.bootCount, reading.nowElapsedMs,
                ).also { if (it.episode != before) EpisodeStore.write(context, it.episode) }
            }
            decision.lines.forEach { line ->
                if (line.template == LibraryLines.YIELD_READ_UNREAD) {
                    if (toldUnread) return@forEach
                    toldUnread = true
                }
                tell(context, line)
            }
            return decision.reason?.takeIf { includeHotSaver || it == YieldReason.CALL }
        }
    }

    /**
     * Our own signals that [StaleCallSignal] found on with no call on the phone are read as off, until each reads off once
     * (then it is trusted again, so a later real recording counts).
     */
    private fun withoutStale(context: Context, signals: CallSignals): CallSignals {
        val stale = EpisodeStore.stale(context)
        if (stale.isEmpty()) return signals
        val stillOn = stale.filterTo(mutableSetOf()) { signals.strong[it] == true }
        if (stillOn != stale) EpisodeStore.setStale(context, stillOn)
        return signals.copy(
            recordingNotice = if ("notice" in stillOn) false else signals.recordingNotice,
            voipRecording = if ("voip" in stillOn) false else signals.voipRecording,
            voipRing = if ("ring" in stillOn) false else signals.voipRing,
        )
    }

    /** One-shot: a fresh line memory per call. */
    fun verdict(context: Context, kind: RunKind): YieldVerdict = Watch(kind).verdict(context)

    /** Everything one read takes, so a test can stand in for the platform. */
    data class Reading(
        val signals: CallSignals,
        val thermal: Int?,
        val saver: Boolean?,
        val charging: Boolean?,
        val bootCount: Int?,
        val nowElapsedMs: Long,
    )

    /** Test seam: the platform reads. The debug hooks `tx_call_up`, `tx_thermal`, `tx_saver` apply inside it. */
    @Volatile
    internal var reader: (Context, Boolean) -> Reading = ::readPlatform

    internal fun readPlatform(context: Context, includeHotSaver: Boolean): Reading {
        val faults = DebugFaults.current()
        val signals = when (faults.text(DebugFaults.Fault.TX_CALL_UP)) {
            "true" -> CallSignals(true, false, AudioModeRead.NOT_NORMAL, false, false, false, false)
            "false" -> CallSignals(false, false, AudioModeRead.NORMAL, false, false, false, false)
            "unread" -> CallSignals(false, false, AudioModeRead.UNREAD, null, null, null, false)
            else -> CallActivity.readDetailed(context)
        }
        if (!includeHotSaver) return Reading(signals, null, null, null, bootCount(context), SystemClock.elapsedRealtime())
        val power = runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull()
        val thermal = if (faults.has(DebugFaults.Fault.TX_THERMAL)) faults.ms(DebugFaults.Fault.TX_THERMAL).toInt()
        else runCatching { power?.currentThermalStatus }.getOrNull()
        val (saver, charging) = when (faults.text(DebugFaults.Fault.TX_SAVER)) {
            // "on" is Saver on with no charger (the SAVER row), so the state machine can be driven on a plugged-in emulator.
            "on" -> true to false
            "off" -> false to readCharging(context)
            "unread" -> null to readCharging(context)
            else -> runCatching { power?.isPowerSaveMode }.getOrNull() to readCharging(context)
        }
        return Reading(signals, thermal, saver, charging, bootCount(context), SystemClock.elapsedRealtime())
    }

    private fun readCharging(context: Context): Boolean? =
        runCatching { context.getSystemService(BatteryManager::class.java)?.isCharging }.getOrNull()

    private fun bootCount(context: Context): Int? =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) }.getOrNull()

    /**
     * The mode-only episode (§4.1): prefs `cv_yield_mode_only`. Survives worker restarts and process death within one boot;
     * a different boot count (or an elapsed clock behind its start) starts a new one. Written only when it changes.
     */
    @DurablePrefs(offMain = "read and written from the transcription worker, its watch loop and the held check, all off main")
    internal object EpisodeStore {
        const val FILE = "cv_yield_mode_only"
        private const val KEY_BOOT = "bootCount"
        private const val KEY_SINCE = "sinceElapsedMs"
        private const val KEY_READ = "everRead"
        private const val KEY_2H = "told2h"
        private const val KEY_6H = "told6h"

        private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

        /** Null when none is stored or it cannot be read (then a new episode starts at the next mode-only reading). */
        fun read(context: Context): Episode? = runCatching {
            val p = prefs(context)
            if (!p.contains(KEY_SINCE)) return@runCatching null
            Episode(
                bootCount = if (p.contains(KEY_BOOT)) p.getInt(KEY_BOOT, 0) else null,
                sinceElapsedMs = p.getLong(KEY_SINCE, 0L),
                everRead = p.getStringSet(KEY_READ, emptySet()).orEmpty().toSet(),
                told2h = p.getBoolean(KEY_2H, false),
                told6h = p.getBoolean(KEY_6H, false),
            )
        }.onFailure { AppLogger.w(TAG, "The mode-only episode could not be read: ${it.javaClass.simpleName}") }.getOrNull()

        private const val KEY_STALE = "stale"

        /** Our own signals found stuck on with no call on the phone (StaleCallSignal); empty when none or unreadable. */
        fun stale(context: Context): Set<String> =
            runCatching { prefs(context).getStringSet(KEY_STALE, emptySet()).orEmpty().toSet() }.getOrDefault(emptySet())

        fun setStale(context: Context, signals: Set<String>) {
            runCatching { prefs(context).edit().putStringSet(KEY_STALE, signals.toSet()).commit() }
        }

        fun addStale(context: Context, signals: Set<String>) = setStale(context, stale(context) + signals)

        fun write(context: Context, episode: Episode?) {
            runCatching {
                val stale = stale(context)
                val edit = prefs(context).edit().clear().putStringSet(KEY_STALE, stale)
                if (episode != null) {
                    episode.bootCount?.let { edit.putInt(KEY_BOOT, it) }
                    edit.putLong(KEY_SINCE, episode.sinceElapsedMs)
                        .putStringSet(KEY_READ, episode.everRead.toSet())
                        .putBoolean(KEY_2H, episode.told2h)
                        .putBoolean(KEY_6H, episode.told6h)
                }
                edit.commit()
            }.onFailure { AppLogger.w(TAG, "The mode-only episode could not be written: ${it.javaClass.simpleName}") }
        }
    }
}

/**
 * The yield half of the worker's 400 ms watch loop (G10 §4.1): a call every [everyTicks]th tick (2 s), and heat and Saver
 * at each pass boundary (a new pass index, or a new recording's token, of this work's live run). Nothing is read while no
 * run runs: the loop exists only during a run.
 */
internal class YieldTicker(
    private val watch: RunYield.Watch,
    private val everyTicks: Int = CALL_EVERY_TICKS,
    private val current: () -> RunToken?,
) {
    private var ticks = 0
    private var lastPass: Pair<Long, Int>? = null

    /** One tick; the reason this run must yield for now, or null. Never throws. */
    fun tick(context: Context): YieldReason? {
        val token = current()
        val pass = token?.let { it.id to it.passIndex }?.takeIf { it.second >= 1 }
        val boundary = pass != null && lastPass != null && pass != lastPass
        if (pass != null) lastPass = pass
        ticks++
        if (!boundary && ticks % everyTicks != 0) return null
        return runCatching { watch.reason(context, includeHotSaver = boundary) }.getOrNull()
    }

    companion object {
        /** 5 × the worker's 400 ms poll = 2 s (§4.1). */
        const val CALL_EVERY_TICKS = 5
    }
}
