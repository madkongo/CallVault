/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import com.baba.callvault.services.recording.aftercall.AfterCallPolicy

/**
 * When MainActivity looks for waiting calls ("Also ask when I open CallVault"). Main thread only; pure, so the lifecycle order is
 * tested without an Activity.
 *
 * Every entry into the foreground counts (owner, 2026-12-09: the screen only came up on a cold start, because a return within 30 s
 * was not a "session" and an unlock-time resume saw the keyguard still up). Not an entry:
 * - a recreation for a configuration change (rotation, dark mode, language): the screen's own open flag carries it over;
 * - a return from a screen CallVault itself opened (the folder picker, a system settings page, a share sheet) within
 *   [OWN_SCREEN_RETURN_MS], which is part of using the app, not opening it.
 *
 * An entry stays pending until it is decided: behind the app lock it waits for the unlock. On a locked phone (the keyguard still
 * going away, [AfterCallPolicy.OnOpen.KEYGUARD]) it waits for the next look only [KEYGUARD_WAIT_MS], the length of an unlock: kept
 * longer, the next focus (a dialog closed, the shade pulled up) would pop the screen up in the middle of use, which is not an entry
 * (review r1 M1). Any other answer, SHOW included, uses it up, so "Later" or the close button keeps the screen away until the next
 * entry; "Later" with a time ([WaitlistSnooze]) keeps it away past entries until that time (SNOOZED). A permission request or a sender CallVault started returns between onStart and onResume ([onOwnScreenResult]).
 */
internal class WaitlistOnOpen(private val ownScreenReturnMs: Long = OWN_SCREEN_RETURN_MS) {

    enum class Entry { COLD, FOREGROUND }

    private var pending: Entry? = null
    private var firstStart: Entry? = null
    private var skipNextStart = false
    private var ownScreenAt = NONE
    private var stoppedAt = NONE
    private var keyguardUntil = NONE
    private var resultCanUndo = false

    /** [savedState]: the activity was re-created from a saved state; [configChange]: that was for a configuration change. */
    fun onCreate(savedState: Boolean, configChange: Boolean) {
        skipNextStart = configChange
        firstStart = if (savedState) Entry.FOREGROUND else Entry.COLD
    }

    /** CallVault opened another screen (any startActivity from the activity) at [now] (elapsedRealtime). */
    fun onOwnScreenLaunched(now: Long) {
        ownScreenAt = now
    }

    /** onStart: returns the entry this start is, or null when it is none. */
    fun onStarted(now: Long): Entry? {
        val back = ownScreenAt != NONE && stoppedAt >= ownScreenAt && now - stoppedAt < ownScreenReturnMs
        val entry = if (skipNextStart || back) null else firstStart ?: Entry.FOREGROUND
        skipNextStart = false
        firstStart = null
        ownScreenAt = NONE
        if (entry != null) {
            pending = entry
            keyguardUntil = NONE
        }
        resultCanUndo = entry == Entry.FOREGROUND
        return entry
    }

    /** onResume: a screen that only paused the app (a dialog-style one) was not left for; its mark must not swallow a later entry. */
    fun onResumed() {
        ownScreenAt = NONE
        resultCanUndo = false
    }

    /**
     * A result of a screen CallVault opened (a permission request, an intent sender) arrived, between onStart and onResume: the start
     * it came with was a return from that screen, not an entry. Only that start's FOREGROUND entry is undone, never a cold start.
     */
    fun onOwnScreenResult() {
        if (resultCanUndo && pending == Entry.FOREGROUND) pending = null
        resultCanUndo = false
    }

    /** A keyguard-kept entry past its wait is dropped at [now]; returns it, for the log, or null. */
    fun expired(now: Long): Entry? {
        if (keyguardUntil == NONE || now <= keyguardUntil) return null
        val dropped = pending
        pending = null
        keyguardUntil = NONE
        return dropped
    }

    fun onStopped(now: Long) {
        stoppedAt = now
    }

    /**
     * The entry to look for now, or null. With the list already up the entry is used up here, so closing it does not bring it back
     * at once. Behind the app lock: null, and the entry is kept for the unlock.
     */
    fun takeCheck(listOpen: Boolean, appLocked: Boolean): Entry? {
        if (listOpen) {
            pending = null
            return null
        }
        return if (appLocked) null else pending
    }

    /** The look ended with [reason] at [now]. Only a locked phone keeps the entry, for the next look within [KEYGUARD_WAIT_MS]. */
    fun onDecided(reason: AfterCallPolicy.OnOpen, now: Long) {
        if (reason != AfterCallPolicy.OnOpen.KEYGUARD) {
            pending = null
            keyguardUntil = NONE
        } else if (keyguardUntil == NONE) {
            keyguardUntil = now + KEYGUARD_WAIT_MS
        }
    }

    companion object {
        /** A return from a screen CallVault opened within this long is still the same use of the app. */
        const val OWN_SCREEN_RETURN_MS = 10 * 60_000L
        /** How long an entry that met a locked phone waits for the unlock (the keyguard going away after the app resumed). */
        const val KEYGUARD_WAIT_MS = 5_000L
        private const val NONE = -1L
    }
}
