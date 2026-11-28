/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics.battery

import com.baba.callvault.system.diagnostics.RecorderUid
import com.baba.callvault.system.diagnostics.battery.RecorderActivityCounts.LogCounts
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The "Battery use" section of a debug report: [BatteryUse] as plain lines a person can read, and a one-line
 * verdict that never claims more than the numbers show.
 */
object BatteryUseReport {

    const val HEADING = "--- Battery use (since last full charge) ---"

    // 📐 ESTIMATES, not measured. Chosen to flag only a clear outlier for a background call recorder that sits idle
    // between calls; none comes from a survey of real phones. Revisit once real reports carry this section.
    /** CallVault app + shell CPU per hour on battery above which the verdict says "high" (~2.5% of one core). */
    const val CPU_HIGH_MS_PER_HOUR = 90_000L

    /** Share of the time on battery held awake by app + shell partial wake locks. */
    const val WAKE_HIGH_FRACTION = 0.05

    /** The app's wake-up alarms per hour on battery. */
    const val ALARMS_HIGH_PER_HOUR = 12

    /** App + shell share of Android's own drain estimate. */
    const val POWER_SHARE_HIGH = 0.10

    /** Recorder start attempts per WALL-CLOCK hour of the log in the period, charger time included (design W3-G12 §3.5). */
    const val STARTS_HIGH_PER_HOUR = 2

    /** Shorter than this on battery and nothing is judged: a few minutes of a call skews every rate. */
    const val MIN_PERIOD_MS = 3_600_000L

    const val NORMAL = "looks normal by these numbers"

    /** Said with every reason that adds the shell uid in: it is not only the recorder. */
    const val SHELL_CAVEAT = "shell also counts adbd, Shizuku and other adb tools"

    private const val HIGH = "high: "
    private const val ESTIMATES = " (limits are estimates)"

    /** A verdict that judged the app alone, because the recorder's own row could not be told apart (§3.5). */
    private const val APP_ONLY = "the app "
    const val ROOT_NOT_JUDGED = "the recorder cannot be judged: it runs as root (uid 0), counted together with every root daemon"
    const val UNKNOWN_NOT_JUDGED = "the recorder cannot be judged: its uid could not be read"

    private const val APP_LABEL = "CallVault app"
    private const val HOUR_MS = 3_600_000L
    private const val MINUTE_MS = 60_000L
    private const val SECOND_MS = 1_000L
    private const val KB = 1_000L
    private const val MB = 1_000_000L
    private const val GB = 1_000_000_000L
    private const val PERCENT = 100

    /**
     * The section's lines, without its heading. [counts] is null when debug logging is off. [recorder] is who the recorder
     * runs as (§3.5): only as the shell user is the shell row the recorder's, and judged with the app.
     */
    fun lines(
        use: BatteryUse,
        counts: LogCounts?,
        zone: TimeZone = TimeZone.getDefault(),
        recorder: RecorderUid = RecorderUid.SHELL,
        nowMs: Long = System.currentTimeMillis(),
    ): List<String> = buildList {
        use.formatProblem?.let { add("Format not recognised ($it): the numbers below are read by position and unverified.") }
        add(period(use, zone))
        add(uidLine(APP_LABEL, use.app))
        add(uidLine("Android System / shell uid ${BatteryCheckin.SHELL_UID} (the recorder, adbd, and any other adb or Shizuku tool)", use.shell))
        use.root?.let { add(uidLine("Root uid 0 (the recorder runs as root; also every other root daemon)", it)) }
        use.app?.topWakeLocks?.takeIf { it.isNotEmpty() }?.let { top ->
            add("Longest CallVault wake locks: " + top.joinToString("; ") { "${it.name} ${it.count}x ${duration(it.ms)}" })
        }
        add(countsLine(counts, use.sinceMillis, zone))
        counts?.let { add(startsLine(it, use.sinceMillis, nowMs)) }
        if (recorder == RecorderUid.UNKNOWN) add("Recorder uid: could not be read, so the shell and root rows above are not counted as the recorder's.")
        add("Transcription on battery vs charger: not recorded by this version.")
        use.notes.forEach { add("Note: $it") }
        val verdict = verdict(use, counts, recorder, nowMs)
        val isJudged = verdict == NORMAL || verdict.startsWith(HIGH) || verdict.startsWith(APP_ONLY)
        add("Verdict: " + verdict + if (isJudged) ESTIMATES else "")
    }

    /**
     * One plain verdict: "looks normal…", "too little time…", or "high: <each reason>". Under a root or unreadable
     * recorder uid (§3.5) the app is judged alone and the verdict says the recorder was not: it never reads plain
     * "looks normal" unless the recorder was judged too.
     */
    fun verdict(
        use: BatteryUse,
        counts: LogCounts?,
        recorder: RecorderUid = RecorderUid.SHELL,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        cannotJudge(use)?.let { return "cannot judge: $it" }
        if (use.onBatteryMs < MIN_PERIOD_MS) return "too little time on battery since the last full charge to judge (${duration(use.onBatteryMs)})"
        val hours = use.onBatteryMs.toDouble() / HOUR_MS
        val withShell = recorder == RecorderUid.SHELL
        val reasons = listOfNotNull(
            starts(counts, use.sinceMillis, nowMs),
            cpu(use, hours, withShell),
            wake(use, withShell),
            alarms(use, hours),
            power(use, withShell),
        )
        val judged = if (reasons.isEmpty()) NORMAL else HIGH + reasons.joinToString("; ")
        return when (recorder) {
            RecorderUid.SHELL -> judged
            RecorderUid.ROOT -> "$APP_ONLY$judged; $ROOT_NOT_JUDGED"
            RecorderUid.UNKNOWN -> "$APP_ONLY$judged; $UNKNOWN_NOT_JUDGED"
        }
    }

    /**
     * Why the numbers cannot carry a verdict, or null when they can. A cut that was cut short or timed out, or one
     * without the app's own row, would otherwise read as "looks normal" — a false all-clear on exactly the report
     * that was sent because something is wrong.
     */
    private fun cannotJudge(use: BatteryUse): String? = when {
        use.formatProblem != null -> "batterystats format not recognised (${use.formatProblem})"
        use.notes.isNotEmpty() -> use.notes.joinToString("; ")
        use.app == null && use.shell == null -> "no batterystats row for the CallVault app or the shell uid"
        use.app == null -> "no batterystats row for the CallVault app"
        else -> null
    }

    /**
     * The start attempts in the log, over `[max(since, log start), now]` in WALL-CLOCK hours (§3.5): the log lines are
     * counted over the whole period, charger time included, so dividing them by the hours on battery overstated the rate.
     * No start time from Android ([sinceMillis] null) gives no rate and no reason.
     */
    private fun starts(counts: LogCounts?, sinceMillis: Long?, nowMs: Long): String? {
        val n = counts?.let { maxOf(it.launchAttempts, it.relaunches) } ?: return null
        val hours = wallHours(counts, sinceMillis, nowMs) ?: return null
        return if (n > STARTS_HIGH_PER_HOUR * hours) startsText(n, hours) else null
    }

    private fun startsLine(counts: LogCounts, sinceMillis: Long?, nowMs: Long): String {
        val n = maxOf(counts.launchAttempts, counts.relaunches)
        val hours = wallHours(counts, sinceMillis, nowMs)
            ?: return "$n recorder start attempts in the log (no rate: Android gave no start time for the period)."
        return startsText(n, hours) + "."
    }

    private fun startsText(n: Int, hours: Double) =
        "$n recorder start attempts in ${"%.1f".format(Locale.US, hours)} h of log (wall clock, charger time included)"

    /** The wall-clock hours from the later of the period's start and the log's first line to [nowMs]; null when unknown or empty. */
    private fun wallHours(counts: LogCounts, sinceMillis: Long?, nowMs: Long): Double? {
        val since = sinceMillis ?: return null
        val from = maxOf(since, counts.logStartMillis ?: since)
        return (nowMs - from).takeIf { it > 0 }?.let { it.toDouble() / HOUR_MS }
    }

    private fun cpu(use: BatteryUse, hours: Double, withShell: Boolean): String? {
        val app = use.app?.cpuMs ?: 0
        val shell = if (withShell) use.shell?.cpuMs ?: 0 else 0
        if (app + shell <= CPU_HIGH_MS_PER_HOUR * hours) return null
        if (!withShell) return "CPU ${duration(app)} in ${duration(use.onBatteryMs)} on battery"
        return "CPU ${duration(app + shell)} in ${duration(use.onBatteryMs)} on battery " +
            "(app ${duration(app)}, shell ${duration(shell)}; $SHELL_CAVEAT)"
    }

    private fun wake(use: BatteryUse, withShell: Boolean): String? {
        val held = (use.app?.partialWakeLockMs ?: 0) + if (withShell) use.shell?.partialWakeLockMs ?: 0 else 0
        if (held <= WAKE_HIGH_FRACTION * use.onBatteryMs) return null
        val caveat = if (withShell) "; $SHELL_CAVEAT" else ""
        return "wake locks held ${duration(held)} (${held * PERCENT / use.onBatteryMs}% of the time on battery$caveat)"
    }

    private fun alarms(use: BatteryUse, hours: Double): String? {
        val alarms = use.app?.wakeupAlarms ?: 0
        return if (alarms > ALARMS_HIGH_PER_HOUR * hours) "$alarms wake-up alarms" else null
    }

    private fun power(use: BatteryUse, withShell: Boolean): String? {
        val total = use.computedDrainMah?.takeIf { it > 0 } ?: return null
        val ours = (use.app?.powerMah ?: 0.0) + if (withShell) use.shell?.powerMah ?: 0.0 else 0.0
        if (ours < POWER_SHARE_HIGH * total) return null
        val caveat = if (withShell) "; $SHELL_CAVEAT" else ""
        return "estimated ${"%.0f".format(Locale.US, ours)} mAh of Android's ${"%.0f".format(Locale.US, total)} mAh estimate " +
            "(${(ours * PERCENT / total).toInt()}%$caveat)"
    }

    private fun period(use: BatteryUse, zone: TimeZone): String = buildString {
        append("Period: ").append(duration(use.onBatteryMs)).append(" on battery")
        val screen = listOfNotNull(
            use.screenOffMs?.let { "screen off ${duration(it)}" },
            use.screenOnMs?.let { "screen on ${duration(it)}" },
        )
        if (screen.isNotEmpty()) append(" (").append(screen.joinToString(", ")).append(')')
        if (use.dropLowPercent != null && use.dropHighPercent != null) {
            append(", battery dropped ")
            append(if (use.dropLowPercent == use.dropHighPercent) "${use.dropLowPercent}" else "${use.dropLowPercent}-${use.dropHighPercent}")
            append('%')
        }
        use.sinceMillis?.let { append(", since ").append(clock(it, zone)) }
        // Zero is "not computed" (seen with the battery reported as unplugged), not a measurement: left out.
        use.computedDrainMah?.takeIf { it > 0 }?.let { append("; Android's estimate of all drain: ").append("%.0f".format(Locale.US, it)).append(" mAh") }
        append('.')
    }

    private fun uidLine(label: String, use: UidUse?): String {
        val isApp = label == APP_LABEL
        if (use == null) return "$label: no row in batterystats (nothing measurable, or the uid was not found)."
        val parts = buildList {
            add("CPU ${duration(use.cpuMs)}")
            add("wake locks ${use.partialWakeLockCount} (${duration(use.partialWakeLockMs)})")
            add("alarms ${use.wakeupAlarms}")
            add("jobs ${use.jobCount} (${duration(use.jobMs)})")
            use.foregroundServiceMs?.let { add("foreground service ${duration(it)}") }
            add("data mobile ${bytes(use.mobileRxBytes + use.mobileTxBytes)} / Wi-Fi ${bytes(use.wifiRxBytes + use.wifiTxBytes)}")
            if (use.mobileRadioActiveMs > 0) add("mobile radio active ${duration(use.mobileRadioActiveMs)}")
            use.powerMah?.let { add("est. ${"%.1f".format(Locale.US, it)} mAh") }
            // Process rows are Android's app processes only: under the shell uid they are com.android.shell, never the
            // recorder (app_process started over ADB), so they would mislead there.
            if (isApp && use.processStarts > 0) add("process starts ${use.processStarts}")
            if (isApp && use.processCrashes > 0) add("crashes ${use.processCrashes}")
            if (isApp && use.processAnrs > 0) add("ANRs ${use.processAnrs}")
        }
        val name = if (isApp) "$label (uid ${use.uid})" else label
        return "$name: " + parts.joinToString(", ")
    }

    private fun countsLine(counts: LogCounts?, sinceMillis: Long?, zone: TimeZone): String {
        if (counts == null) return "From CallVault's own log: not counted (debug logging is off)."
        val head = "From CallVault's own log since then: ${counts.launchAttempts} recorder launch attempts, " +
            "${counts.relaunches} keep-alive relaunches, ${counts.adbRebuilds} ADB connection rebuilds."
        val logStart = counts.logStartMillis
        val isShorter = logStart != null && sinceMillis != null && logStart > sinceMillis
        return if (isShorter) "$head (the log only goes back to ${clock(logStart!!, zone)})" else head
    }

    private fun clock(millis: Long, zone: TimeZone): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = zone }.format(Date(millis))

    /** `0s`, `<1s`, `59s`, `2m10s`, `6h00m`. */
    fun duration(ms: Long): String {
        val h = ms / HOUR_MS
        val m = ms % HOUR_MS / MINUTE_MS
        val s = ms % MINUTE_MS / SECOND_MS
        return when {
            ms in 1 until SECOND_MS -> "<1s"
            h > 0 -> "%dh%02dm".format(Locale.US, h, m)
            m > 0 -> "%dm%02ds".format(Locale.US, m, s)
            else -> "${s}s"
        }
    }

    /** `0 B`, `900 KB`, `1.5 MB`, decimal units. */
    fun bytes(n: Long): String = when {
        n >= GB -> "%.1f GB".format(Locale.US, n.toDouble() / GB)
        n >= MB -> "%.1f MB".format(Locale.US, n.toDouble() / MB)
        n >= KB -> "${n / KB} KB"
        else -> "$n B"
    }
}
