/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.content.Context
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.health.OemKillNotice.Decision
import com.baba.callvault.system.health.OemKillNotice.Kill
import com.baba.callvault.system.phone.Rom
import com.baba.callvault.system.phone.RomDetector
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The Android side of [OemKillNotice] (BabApps #533): reads the app's own exit records, tells the always-on log, posts the one notification and
 * hands the Home card its model. Every entry point is off the main thread and never throws. A failure to read is "no card, no notification"
 * with one line, never a false one (design 6, "Notice decide").
 */
object OemKillNoticeRunner {

    private const val TAG = "CV:OemKillNotice"
    private const val REPORT_NEWEST = 5

    /** What the Home card shows now. */
    data class CardModel(
        val variant: OemKillNotice.Variant,
        val kill: Kill,
        val killsLastDay: Int,
        val rom: Rom,
        val cappedCount: Int,
        /** The text chosen for this kill (BabApps #558): Recents-specific for a Recents clean, no battery advice when battery use is free. */
        val text: OemKillWording.Text = OemKillWording.Text.NONE,
    )

    /** [kills] are only those since the current install or update ([installedAt], 0 = unknown, then all are kept). */
    private data class Reading(val kills: List<Kill>, val decision: Decision, val state: OemKillNotice.State, val installedAt: Long)

    /** A card or a notification is due: only then does the recorder's fact change anything that is shown or logged. */
    fun factWanted(decision: Decision): Boolean = decision.card != null || decision.notify

    private fun read(context: Context, now: Long, fact: OemReturnFact.Fact? = null): Reading {
        val app = context.applicationContext
        // The debug proof seam is applied inside AppStopHistory.exits, so this and every other card read the same record.
        val records = AppStopHistory.exits(app, 0)
        val all = OemKillNotice.consider(records, app.packageName)
        val installedAt = installedAt(app)
        val state = OemKillStore.load(app)
        val on = AppPreferences(app).getRecordingState() != RecordingState.STOPPED
        return Reading(OemKillNotice.sinceInstall(all, installedAt), OemKillNotice.decide(all, state, now, on, fact, installedAt), state, installedAt)
    }

    /**
     * The current install or update's time (BabApps #558): kills before it are an earlier version's story. Unreadable is 0, which keeps every
     * kill as before (never a silent drop); the plain "oem notice" line then reads as it did before this anchor.
     */
    private fun installedAt(app: Context): Long = try {
        app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime
    } catch (e: Exception) {
        AppLogger.w(TAG, "Could not read the install time: ${e.javaClass.simpleName}")
        0L
    }

    /** Battery use is free (exempt and unrestricted) by the same reads the risk card uses; null when either could not be read. */
    private fun batteryFree(app: Context): Boolean? = try {
        val reading = RecordingRiskReasons.readRaw(app)
        OemKillWording.batteryFree(reading.batteryLimited, reading.backgroundRestricted)
    } catch (e: RuntimeException) {
        AppLogger.w(TAG, "Could not read the battery state: ${e.javaClass.simpleName}")
        null
    }

    private fun textOf(decision: Decision, batteryFree: Boolean?): OemKillWording.Text {
        val variant = decision.card ?: return OemKillWording.Text.NONE
        val kill = decision.kill ?: return OemKillWording.Text.NONE
        return OemKillWording.textOf(variant, kill.cause, batteryFree)
    }

    /** At every main-process start, beside [UserStopNotice.onAppStart]: log what was seen and decided, post the notification when due. */
    fun onAppStart(context: Context) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        val reading = try {
            read(app, now)
        } catch (e: RuntimeException) {
            CallEndLog.record(app, SafeLine.of(SystemLines.OEM_NOTICE_UNREAD, Arg.cls(e)))
            return
        } catch (e: LinkageError) {
            // Android 10 has no exit history.
            CallEndLog.record(app, SafeLine.of(SystemLines.OEM_NOTICE_UNREAD, Arg.cls(e)))
            return
        }
        // Capped and "brought itself back" are the recorder's word, not the app's count (GP-M2): ask it whenever a card or a notification is due
        // (the log must name the card that is shown), waiting a moment for the binder the recorder hands over as it starts the app.
        val asked = if (factWanted(reading.decision)) recorderFact(FACT_WAIT_MS) else null
        val decision = if (asked != null) read(app, now, asked).decision else reading.decision
        decision.kill?.let { logSeen(app, it) }
        CallEndLog.record(app, SafeLine.of(SystemLines.OEM_NOTICE, Arg.code(decision.why), Arg.flag(decision.card != null), Arg.flag(decision.notify)))
        asked?.let { CallEndLog.record(app, SafeLine.of(SystemLines.OEM_FACT, Arg.count(it.returns24), Arg.flag(it.capped), Arg.flag(it.lastReturnAgeS != null))) }
        decision.card?.let { CallEndLog.record(app, SafeLine.of(SystemLines.OEM_NOTICE_CARD, Arg.code(it), Arg.flag(asked != null))) }
        // One line per start that saw a kill (BabApps #558): its exit reason, the variant and text chosen, shown or why not, the battery state.
        val free = if (decision.card != null) batteryFree(app) else null
        OemKillDecisionLog.lineOrNull(decision, textOf(decision, free), free)?.let { CallEndLog.record(app, it) }
        if (decision.heldNow) {
            val held = OemKillStore.markHeld(app, now)
            saved(app, OemKillStore.Mark.HELD, held)
            if (held) CallEndLog.record(app, SafeLine.of(SystemLines.OEM_HELD))
        }
        registerCapText(app)
        if (decision.notify && decision.card != null && decision.kill != null) {
            // The mark is written only after the system took the notification, so a refusal shows it again at the next start.
            val shown = OemKillNotifier.post(app, decision.card, decision.kill, OemKillNotice.cappedCount(asked, killsLastDay(reading.kills, now)))
            if (shown) saved(app, OemKillStore.Mark.NOTIFIED, OemKillStore.markNotified(app, now))
        }
    }

    /** A failed write is one line; without it a notification would repeat at every start with nothing in the log. */
    private fun saved(app: Context, mark: OemKillStore.Mark, ok: Boolean) {
        if (!ok) CallEndLog.record(app, SafeLine.of(SystemLines.OEM_MARK_NOT_SAVED, Arg.code(mark)))
    }

    private const val FACT_WAIT_MS = 3_000L
    private const val FACT_STEP_MS = 250L

    /** The recorder's own numbers, or null when it is not connected (inside [waitMs]) or does not answer in this shape: unknown, never "no returns". */
    private fun recorderFact(waitMs: Long): OemReturnFact.Fact? {
        val service = serviceWithin(waitMs) ?: return null
        return runCatching { OemReturnFact.decode(service.diagnosticDump(OemReturnFact.DUMP_KEY, null)) }.getOrNull()
    }

    private fun serviceWithin(waitMs: Long): com.baba.callvault.server.IRecorderService? {
        var waited = 0L
        while (true) {
            RecorderConnection.service?.let { return it }
            if (waited >= waitMs) return null
            try {
                Thread.sleep(FACT_STEP_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
            waited += FACT_STEP_MS
        }
    }

    /** Hands the recorder the localized text it posts itself when its day cap is spent (the app is dead then). Best effort; the recorder has an English default. */
    fun registerCapText(context: Context) {
        val service = RecorderConnection.service ?: return
        runCatching {
            val words = LocalizedContext.of(context.applicationContext)
            val text = words.getString(R.string.oem_kill_capped, OemReturnFact.RETURNS_PER_DAY + 1)
            service.diagnosticDump(OemReturnFact.CAP_TEXT_KEY, words.getString(R.string.oem_kill_title) + "\u0001" + text)
        }
    }

    /** One always-on line per kill, once: a restart does not repeat it. */
    private fun logSeen(app: Context, kill: Kill) {
        if (kill.atMillis <= OemKillStore.loggedKillAt(app)) return
        CallEndLog.record(
            app,
            SafeLine.of(
                SystemLines.OEM_KILL_SEEN,
                Arg.code(kill.cause.kind), Arg.code(OemKillText.featureOf(kill.cause)), Arg.count(kill.importance ?: 0), Arg.flag(kill.forceStopRecord),
            ),
        )
        saved(app, OemKillStore.Mark.LOGGED, OemKillStore.markLogged(app, kill.atMillis))
    }

    private fun killsLastDay(kills: List<Kill>, now: Long): Int = kills.count { now - it.atMillis in 0 until OemKillNotice.DAY_MS }

    /** The Home card's model, or null. Off the main thread. */
    fun card(context: Context): CardModel? = try {
        val now = System.currentTimeMillis()
        registerCapText(context)
        val fact = recorderFact(0L)
        val reading = read(context, now, fact)
        val variant = reading.decision.card
        val kill = reading.decision.kill
        if (variant == null || kill == null) {
            null
        } else {
            val count = killsLastDay(reading.kills, now)
            CardModel(variant, kill, count, rom(), OemKillNotice.cappedCount(fact, count), textOf(reading.decision, batteryFree(context.applicationContext)))
        }
    } catch (e: RuntimeException) {
        cardUnread(context, e)
    } catch (e: LinkageError) {
        cardUnread(context, e)
    }

    private fun cardUnread(context: Context, t: Throwable): CardModel? {
        CallEndLog.record(context, SafeLine.of(SystemLines.OEM_CARD_UNREAD, Arg.cls(t)))
        return null
    }

    fun dismiss(context: Context, kill: Kill): Boolean = OemKillStore.dismiss(context, kill.atMillis).also { saved(context, OemKillStore.Mark.DISMISSED, it) }

    /** The user tapped the phone's screen button from the card: [screen] is the probed screen's word, null when App info opened. */
    fun screenOpened(context: Context, screen: Enum<*>?) {
        val app = context.applicationContext
        if (OemKillStore.markScreenOpened(app, System.currentTimeMillis()).also { saved(app, OemKillStore.Mark.SCREEN, it) }) {
            CallEndLog.record(app, if (screen != null) SafeLine.of(SystemLines.OEM_SCREEN_OPENED, Arg.code(screen)) else SafeLine.of(SystemLines.OEM_SCREEN_APP_INFO))
        }
    }

    /** The closed word of the probed screen the button opens, or null for App info. */
    fun screenIdOf(screen: com.baba.callvault.system.phone.MakerBackgroundScreens.MakerScreen?): Enum<*>? {
        val component = screen?.intent?.component ?: return null
        return com.baba.callvault.system.phone.MakerBackgroundScreens.Id.entries
            .firstOrNull { it.className == component.className && it.packageName == component.packageName }
    }

    private fun rom(): Rom = runCatching { RomDetector.detect(com.baba.callvault.system.phone.PhoneProfileReader::systemProperty) }.getOrDefault(Rom(com.baba.callvault.system.phone.RomFamily.UNKNOWN, null))


    /** The report section's lines (design 3.4): counts per cause, the newest five, the card state. Time is the phone's own, no personal data. */
    fun reportLines(context: Context): List<String> = try {
        val now = System.currentTimeMillis()
        val reading = read(context, now, recorderFact(0L))
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val counts = reading.kills.groupingBy { "${it.cause.kind}/${OemKillText.featureOf(it.cause)}" }.eachCount().entries
            .joinToString(", ") { "${it.key}=${it.value}" }.ifEmpty { "none" }
        val state = reading.state
        listOf(
            "--- Phone closed the app (OEM kills) ---",
            "kills told by this section (anchored or left stopped, since the install at ${stamp(reading.installedAt, time)}): ${reading.kills.size}; by cause: $counts",
        ) + reading.kills.take(REPORT_NEWEST).map {
            "kill ${time.format(Date(it.atMillis))} ${it.cause.kind} ${OemKillText.featureOf(it.cause)} importance=${it.importance ?: "?"} forceStopRecord=${it.forceStopRecord}"
        } + listOf(
            "card: ${reading.decision.card ?: "none"} (${reading.decision.why}); dismissedAt=${stamp(state.cardDismissedAt, time)} " +
                "screenOpenedAt=${stamp(state.screenOpenedAt, time)} heldSince=${stamp(state.heldSince, time)} notifiedAt=${stamp(state.lastNotifiedAt, time)}",
        )
    } catch (e: RuntimeException) {
        listOf("--- Phone closed the app (OEM kills) ---", "unavailable: ${e.javaClass.simpleName}")
    } catch (e: LinkageError) {
        listOf("--- Phone closed the app (OEM kills) ---", "unavailable: ${e.javaClass.simpleName}")
    }

    private fun stamp(at: Long, time: SimpleDateFormat): String = if (at == 0L) "never" else time.format(Date(at))
}
