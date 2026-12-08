/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.aftercall

import android.app.NotificationManager
import com.baba.callvault.data.AppPreferences.AfterCallAskStyle
import com.baba.callvault.data.AppPreferences.AfterCallMode
import com.baba.callvault.data.AppPreferences.AfterCallUnanswered
import java.util.Locale

/**
 * The rules of "keep or delete after the call", with no Android in them so each one is unit-tested.
 *
 * See docs/dev-notes/2026-11-06-keep-or-delete-plan.md for the decided behaviour.
 */
object AfterCallPolicy {

    /**
     * Notification ids for the per-recording question: [NOTIFICATION_ID_BASE] + 0..[NOTIFICATION_ID_SPAN]-1.
     *
     * A band of its own, clear of every fixed id CallVault posts (1, 2, 3, 5, 42, 43, 4242, 4712–4724), so a
     * question can never replace a recorder or health notification. Per recording rather than one shared id,
     * because two calls back to back must each keep their own question.
     */
    const val NOTIFICATION_ID_BASE = 6000
    const val NOTIFICATION_ID_SPAN = 1000

    /** How long an unanswered question waits before "If I don't answer" is applied. */
    const val UNANSWERED_DELAY_MS = 24 * 60 * 60_000L

    /** How long "Recording deleted · Undo" stays undoable before the files really go. */
    const val DELETE_UNDO_WINDOW_MS = 10_000L

    private const val SECONDS_PER_MINUTE = 60L
    private const val SECONDS_PER_HOUR = 3_600L

    /** What the 24-hour check does with a recording. */
    enum class UnansweredAction {
        /** Already answered (or deleted): nothing left to do. */
        NOTHING,
        /**
         * The recording is gone from the catalog — a merge consumed or renamed it — so only the wait ends.
         * Running hand-offs or a delete against a name that no longer exists would act on nothing, or worse,
         * on whatever reuses the name.
         */
        RELEASE,
        /** Run the held hand-offs, as if Keep had been tapped. */
        KEEP,
        /** Delete it, with no Undo: nobody is looking at the phone to undo it. */
        DELETE,
        /**
         * The question was shown less than a day ago: its own 24 hours have not passed, so the check is asked again
         * for what is left. Nothing is deleted or released.
         */
        DEFER,
    }

    /** The facts the 24-hour check decides on, gathered by the worker when it runs. */
    data class HeldFacts(
        val stillPending: Boolean,
        val inCatalog: Boolean,
        val deleteRequested: Boolean,
        /** Starred, flagged, tagged, noted or transcribed: the user did something with this call. */
        val engaged: Boolean,
        /**
         * When the question first reached the user (a notification posted, or the pop-up on screen), or 0 when it never
         * did or that is not known. Nothing is deleted for a question nobody was shown (C104).
         */
        val shownAtMs: Long = 0L,
        val nowMs: Long = 0L,
        /** The distribution freeze is active (a filter cannot be read, or its window is not reviewed): nothing is deleted unasked. */
        val frozen: Boolean,
        /** The chosen "Decide after" period (already through [effectiveChoice]). */
        val delayMs: Long = UNANSWERED_DELAY_MS,
        /** When the question was asked (hold time); 0 when unknown. Keep counts from here. */
        val askedAtMs: Long = 0L,
        /** When a stricter Delete took effect (`after_call_unanswered_since`); 0 = never. Delete counts from the later of this and the first showing. */
        val sinceMs: Long = 0L,
        /** The wall-clock high-water mark recorded when [shownAtMs] was stamped; a showing earlier than it was stamped by a wrong clock. */
        val shownHwmMs: Long = 0L,
        /** `elapsedRealtime` at the first showing, and whether the phone is still in the boot it was stamped in. Unknown boot reads as the wall clock. */
        val shownElapsedMs: Long = 0L,
        val shownSameBoot: Boolean = false,
        val nowElapsedMs: Long = 0L,
    )

    /** The "Decide after" choices, in hours. Anything else reads as [DEFAULT_UNANSWERED_HOURS]: a bad import can never shorten a delete. */
    val DELAY_HOURS: List<Int> = listOf(1, 6, 24, 72, 168)
    const val DEFAULT_UNANSWERED_HOURS = 24
    const val MAX_UNANSWERED_HOURS = 168
    private const val MS_PER_HOUR = 3_600_000L

    fun delayHoursOf(stored: Int): Int = if (stored in DELAY_HOURS) stored else DEFAULT_UNANSWERED_HOURS

    fun delayMsOf(hours: Int): Long = delayHoursOf(hours) * MS_PER_HOUR

    /** What a reader acts on: the choice and its period after the rules that make a stored value safe. */
    data class Effective(val choice: AfterCallUnanswered, val hours: Int) {
        val delayMs: Long get() = hours * MS_PER_HOUR
    }

    /**
     * The one function every reader goes through. "Keep asking" with backup OFF would be a hold with no copy off the phone and no
     * limit, so it reads as Keep after 7 days (H1). Hours outside the list read as 24.
     */
    fun effectiveChoice(setting: AfterCallUnanswered, storedHours: Int, backupOn: Boolean): Effective = when {
        setting == AfterCallUnanswered.WAIT && !backupOn -> Effective(AfterCallUnanswered.KEEP, MAX_UNANSWERED_HOURS)
        setting == AfterCallUnanswered.WAIT -> Effective(AfterCallUnanswered.WAIT, MAX_UNANSWERED_HOURS)
        else -> Effective(setting, delayHoursOf(storedHours))
    }

    /**
     * Whether a stored first-showing time can be trusted (M4, C104). It must be set, not before the question was asked, not in the
     * future, and not before the wall-clock high-water mark seen when it was stamped (a phone that booted with a past date).
     * Anything else is UNKNOWN, which reads as "not shown": nothing is deleted.
     */
    fun validShownAt(shownAtMs: Long, askedAtMs: Long, shownHwmMs: Long, nowMs: Long): Boolean =
        shownAtMs > 0L && shownAtMs >= askedAtMs && shownAtMs <= nowMs && shownAtMs >= shownHwmMs

    /**
     * Whether [delayMs] has passed since [startMs]. In the boot the showing was stamped in, the monotonic clock decides (a wall clock
     * that moved cannot shorten it); otherwise the wall clock, where a clock that went backwards only makes the time look shorter.
     * A [since] later than the showing starts the count on the wall clock.
     */
    fun delayPassed(facts: HeldFacts, startMs: Long): Boolean {
        val monotonic = facts.shownSameBoot && facts.shownElapsedMs > 0L && startMs == facts.shownAtMs
        return if (monotonic) facts.nowElapsedMs - facts.shownElapsedMs >= facts.delayMs else facts.nowMs - startMs >= facts.delayMs
    }

    /** How long until the next look, never below a minute so a DEFER cannot spin. */
    fun waitLeftMs(setting: AfterCallUnanswered, facts: HeldFacts): Long {
        val left = if (setting == AfterCallUnanswered.DELETE_AFTER_24H) {
            val start = maxOf(facts.shownAtMs, facts.sinceMs)
            val monotonic = facts.shownSameBoot && facts.shownElapsedMs > 0L && start == facts.shownAtMs
            if (monotonic) facts.shownElapsedMs + facts.delayMs - facts.nowElapsedMs else start + facts.delayMs - facts.nowMs
        } else {
            maxOf(askedAtMs(facts), 0L) + facts.delayMs - facts.nowMs
        }
        return left.coerceIn(MIN_DEFER_MS, facts.delayMs)
    }

    private fun askedAtMs(facts: HeldFacts) = minOf(facts.askedAtMs, facts.nowMs)
    private const val MIN_DEFER_MS = 60_000L

    /** Whether a finished recording is held for the question instead of handed off at once. */
    fun shouldAsk(mode: AfterCallMode): Boolean = mode == AfterCallMode.ASK

    /**
     * Whether the question can actually reach the user. A hold whose question can never be seen is a recording
     * that silently gets no Drive copy and no transcript for a day, or is deleted unasked — so when this is
     * false the call is treated exactly as in Keep mode.
     *
     * @param channelImportance the question channel's importance, or null when it has not been created yet
     *   (it is then created with ours, which is not NONE).
     */
    fun canShowQuestion(hasPermission: Boolean, notificationsEnabled: Boolean, channelImportance: Int?): Boolean =
        hasPermission && notificationsEnabled && channelImportance != NotificationManager.IMPORTANCE_NONE

    /**
     * Whether a fresh call-end question also opens the pop-up. Only for the Pop-up style, only with the
     * overlay permission (it is what lets a background app open a window at all), and never over the lock
     * screen — a locked phone gets the notification, which the lock screen already shows without the name.
     */
    fun shouldPopUp(style: AfterCallAskStyle, canDrawOverlays: Boolean, keyguardLocked: Boolean): Boolean =
        style == AfterCallAskStyle.POPUP && canDrawOverlays && !keyguardLocked

    /**
     * Whether the audio mode says a call is ringing or under way (phone or app call), when the pop-up must stay
     * off the screen. 4 is AudioManager.MODE_CALL_SCREENING (API 30), written as a number to keep this file pure.
     */
    fun isCallAudioMode(mode: Int): Boolean = mode == MODE_RINGTONE || mode == MODE_IN_CALL ||
        mode == MODE_IN_COMMUNICATION || mode == MODE_CALL_SCREENING || mode == MODE_CALL_REDIRECT ||
        mode == MODE_COMMUNICATION_REDIRECT

    private const val MODE_RINGTONE = 1
    private const val MODE_IN_CALL = 2
    private const val MODE_IN_COMMUNICATION = 3
    private const val MODE_CALL_SCREENING = 4
    private const val MODE_CALL_REDIRECT = 5
    private const val MODE_COMMUNICATION_REDIRECT = 6

    /**
     * How long the pop-up ignores Keep and Delete after a card appears (or changes to the next recording): a
     * thumb still on the screen from ending the call must not answer a question it never saw.
     */
    const val TAP_GUARD_MS = 400L

    /** Whether a tap at [nowMs] may answer a card shown at [shownAtMs] (both on the same monotonic clock). */
    fun acceptsTap(shownAtMs: Long, nowMs: Long): Boolean = nowMs - shownAtMs >= TAP_GUARD_MS

    /** A Delete tap that reaches the receiver while the phone is locked is not honoured (it needs the unlock first). */
    fun shouldRefuseDelete(isDeviceLocked: Boolean): Boolean = isDeviceLocked

    /** How long a Delete that reads the phone as locked is re-checked, and how often (C77, Android 14). */
    const val UNLOCK_SETTLE_MS = 1_500L
    const val UNLOCK_POLL_MS = 100L

    /** True only if the phone still reads as locked after [UNLOCK_SETTLE_MS]; an unlocked read returns at once. */
    fun isLockedAfterSettling(isLocked: () -> Boolean, sleep: (Long) -> Unit): Boolean {
        var waited = 0L
        while (isLocked()) {
            if (waited >= UNLOCK_SETTLE_MS) return true
            sleep(UNLOCK_POLL_MS)
            waited += UNLOCK_POLL_MS
        }
        return false
    }

    /** Hold only when the user asked to be asked AND the question can be shown. */
    fun shouldHold(mode: AfterCallMode, canShowQuestion: Boolean): Boolean = shouldAsk(mode) && canShowQuestion

    /**
     * The next question's notification id after [last]: monotonic through the band, wrapping at its end.
     * Allocated rather than hashed from the name, so two recordings can never share an id (and replace each
     * other's question) until a thousand questions later. Anything outside the band starts it afresh.
     */
    fun nextNotificationId(last: Int?): Int {
        if (last == null || last !in NOTIFICATION_ID_BASE until NOTIFICATION_ID_BASE + NOTIFICATION_ID_SPAN) {
            return NOTIFICATION_ID_BASE
        }
        return NOTIFICATION_ID_BASE + (last - NOTIFICATION_ID_BASE + 1) % NOTIFICATION_ID_SPAN
    }

    /** How long is left of the 24 hours that began when the question was first shown; zero when overdue. */
    fun remainingAfterShownMs(shownAtMs: Long, nowMs: Long): Long =
        (shownAtMs + UNANSWERED_DELAY_MS - nowMs).coerceIn(0L, UNANSWERED_DELAY_MS)

    /** How long is left of a question's 24 hours at [now]; zero when overdue, so the check runs at once. */
    fun remainingUnansweredDelayMs(askedAt: Long, now: Long, delayMs: Long = UNANSWERED_DELAY_MS): Long =
        (askedAt + delayMs - now).coerceIn(0L, delayMs)

    /**
     * Whether startup should post a held recording's question again (it may have been lost to a reboot or a
     * killed process). Not after Delete — the "deleted" notice and its delete work stand — and not after the
     * user swiped it away, which is their way of saying "not now", not a request to be asked on every start.
     */
    fun shouldRepostQuestion(deleteRequested: Boolean, dismissed: Boolean): Boolean = !deleteRequested && !dismissed

    /**
     * What the 24-hour check does. The setting is read when the check RUNS, not when it was scheduled: a user
     * who switches "If I don't answer" to Keep in the meantime must not lose a recording to the old choice.
     *
     * A tapped Delete is always honoured. An unanswered question under "Delete after 24 hours" is still kept
     * when the user engaged with the recording: starring, marking, tagging, noting or transcribing a call is
     * an answer of its own, and deleting it would destroy exactly what they had just added.
     *
     * And it is only ever deleted for a question the user was SHOWN, a full day ago (C104): a hold whose question
     * never reached the screen (a pop-up parked off-screen, a notification the phone dropped) is kept, and one shown
     * later than it was asked gets its own 24 hours from the first showing. Anything unknown reads as not shown.
     */
    fun unansweredAction(setting: AfterCallUnanswered, facts: HeldFacts): UnansweredAction = when {
        !facts.stillPending -> UnansweredAction.NOTHING
        !facts.inCatalog -> UnansweredAction.RELEASE
        facts.deleteRequested -> UnansweredAction.DELETE
        // G09-A r5 rule 4: NOTHING, not DEFER (an overdue DEFER re-runs at once). The lift reschedules the check.
        facts.frozen -> UnansweredAction.NOTHING
        // Keep asking never decides. (With backup off the caller has already turned it into Keep after 7 days.)
        setting == AfterCallUnanswered.WAIT -> UnansweredAction.NOTHING
        setting != AfterCallUnanswered.DELETE_AFTER_24H || facts.engaged -> keepOrDefer(setting, facts)
        !validShownAt(facts.shownAtMs, facts.askedAtMs, facts.shownHwmMs, facts.nowMs) -> UnansweredAction.KEEP
        delayPassed(facts, maxOf(facts.shownAtMs, facts.sinceMs)) -> UnansweredAction.DELETE
        else -> UnansweredAction.DEFER
    }

    /** Keep counts from the question's start; a check that runs early (the period was lengthened) looks again later. */
    private fun keepOrDefer(setting: AfterCallUnanswered, facts: HeldFacts): UnansweredAction =
        if (setting == AfterCallUnanswered.KEEP && facts.askedAtMs > 0L && facts.nowMs > 0L &&
            facts.nowMs - minOf(facts.askedAtMs, facts.nowMs) < facts.delayMs
        ) UnansweredAction.DEFER else UnansweredAction.KEEP

    /**
     * Whether [fileName] in the recordings folder belongs to a recording still waiting for its answer — the
     * audio itself or a sidecar beside it (.json details, .md transcript), matched by base name, so a sweep
     * copies none of them to Drive before the user has said keep.
     */
    fun isHeldFile(fileName: String, heldNames: Set<String>): Boolean {
        if (heldNames.isEmpty()) return false
        if (fileName in heldNames) return true
        val base = fileName.substringBeforeLast('.', fileName)
        return heldNames.any { it.substringBeforeLast('.', it) == base }
    }

    /** Why the waiting-calls list is, or is not, shown when the app opens. The order is the order the conditions are checked in. */
    enum class OnOpen { SHOW, OFF, WIZARD, KEYGUARD, CALL, OVERLAY, NONE, SESSION, DESTINATION }

    /** A session is a cold launch or a return after this long in the background; the folder picker or a permission screen is not one. */
    const val NEW_SESSION_BACKGROUND_MS = 30_000L

    /**
     * Whether the app's start shows the list of waiting calls (GitHub #94). All nine conditions must hold; the first that fails is the
     * reason, which is logged once per session. The app lock is not a parameter: the list is drawn only inside the unlocked app.
     */
    fun shouldShowWaitingOnOpen(
        askOnOpen: Boolean, modeIsAsk: Boolean, wizardDone: Boolean, keyguardLocked: Boolean, callInProgress: Boolean,
        overlayShowing: Boolean, waitingCount: Int, newSession: Boolean, launchHasDestination: Boolean,
    ): OnOpen = when {
        !askOnOpen || !modeIsAsk -> OnOpen.OFF
        !wizardDone -> OnOpen.WIZARD
        keyguardLocked -> OnOpen.KEYGUARD
        callInProgress -> OnOpen.CALL
        overlayShowing -> OnOpen.OVERLAY
        waitingCount <= 0 -> OnOpen.NONE
        !newSession -> OnOpen.SESSION
        launchHasDestination -> OnOpen.DESTINATION
        else -> OnOpen.SHOW
    }

    /** A new session: a fresh creation, or [backgroundMs] (elapsedRealtime) of at least [NEW_SESSION_BACKGROUND_MS]. Unknown (< 0) is not new. */
    fun isNewSession(createdFresh: Boolean, backgroundMs: Long): Boolean = createdFresh || backgroundMs >= NEW_SESSION_BACKGROUND_MS

    /** "m:ss", or "h:mm:ss" from an hour up; null when the length is unknown (≤ 0), so the title omits it. */
    fun formatDuration(durationMs: Long): String? {
        if (durationMs <= 0L) return null
        val total = durationMs / 1_000L
        val hours = total / SECONDS_PER_HOUR
        val minutes = (total % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE
        val seconds = total % SECONDS_PER_MINUTE
        return if (hours > 0) {
            String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.ROOT, "%d:%02d", minutes, seconds)
        }
    }
}
