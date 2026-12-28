/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The text of a note while it is being typed.
 *
 * The field shows [text] — the draft — never the database's echo of it. Binding the field to the
 * stored value sent every keystroke through Room and back before it appeared; a fast typist lost
 * the race, the IME's composing text was reset under it, and letters came out swapped or missing
 * ("hello note" typed over adb read "o otehe"). Reported on 2.4.1 as "you cannot save a note".
 *
 * Saves [debounceMs] after the last keystroke, and at once on [flush] (leaving the screen, or the app). A
 * value that changes in the store while nothing is being typed — a merge — replaces the draft. [save] must not run in
 * the composition's scope: recreation cancels it in the same disposal that flushes ([com.baba.callvault.data.UserWrites]).
 */
class NoteDraft(
    initial: String,
    private val scope: CoroutineScope,
    private val debounceMs: Long,
    private val save: (String) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    var text by mutableStateOf(initial)
        private set

    /**
     * True while the last save failed and waits for a retry (r2): the field keeps the user's text and never snaps back to
     * the older stored value; the screen says it is not saved yet.
     */
    var retrying by mutableStateOf(false)
        private set

    /** The writer's answer for this note: true while its last save is waiting for a retry. */
    fun saveFailed(failed: Boolean) {
        retrying = failed
    }

    /** True when the store holds what the field shows. */
    var isSaved by mutableStateOf(true)
        private set

    private var pending: Job? = null

    /**
     * The text last handed to [save] and when (L7). Saves land in order (one FIFO), but an OLDER value's echo can still
     * reach [stored] after a newer one was queued; adopting it would revert the field. Until the echo of this value
     * arrives, or [ECHO_WAIT_MS] pass, other store values are ignored; then idle adoption resumes (a merge needs it).
     */
    private var lastEnqueued: String? = null
    private var lastEnqueuedAt = 0L

    /** The keyboard's [typed] text, held to [NoteLimit] first: new input stops at the limit, an old long note stays whole. */
    fun edit(typed: String) {
        val new = NoteLimit.accept(text, typed)
        if (new == text && isSaved) return
        text = new
        isSaved = false
        pending?.cancel()
        pending = scope.launch {
            delay(debounceMs)
            commit()
        }
    }

    /** Saves now if anything is unsaved. Called when the field goes away. */
    fun flush() {
        pending?.cancel()
        pending = null
        if (!isSaved) commit()
    }

    /** The store's current value: adopted unless letters are being typed over it, or it is an older echo (L7). */
    fun stored(value: String) {
        if (retrying && value != text) return // a failed save: the typed text stays, the older store value is not adopted
        val waiting = lastEnqueued
        if (waiting != null) {
            if (value != waiting && clock() - lastEnqueuedAt < ECHO_WAIT_MS) return
            lastEnqueued = null
        }
        if (isSaved && value != text) text = value
    }

    private fun commit() {
        save(text)
        lastEnqueued = text
        lastEnqueuedAt = clock()
        isSaved = true
    }

    companion object {
        /** Long enough to cover a pause between words, short enough that leaving never waits. */
        const val DEBOUNCE_MS = 600L

        /** How long an older store value is ignored while the echo of the last save is awaited (L7). */
        const val ECHO_WAIT_MS = 5_000L
    }
}

/**
 * A [NoteDraft] for [stored], one per [key] (the recording), following the store while idle and
 * saved through the latest [onSave]. Switching recordings flushes the old draft before the new one
 * starts, so a note half-typed on one call is never written under the next.
 */
@Composable
fun rememberNoteDraft(stored: String, key: Any?, onSave: (String) -> Unit, saveFailed: Boolean = false): NoteDraft {
    val scope = rememberCoroutineScope()
    val latestSave = rememberUpdatedState(onSave)
    val latestKey = rememberUpdatedState(key)
    val draft = remember(key) {
        NoteDraft(
            stored, scope, NoteDraft.DEBOUNCE_MS,
            ownerBoundSave(key, { latestKey.value }, onSave) { latestSave.value },
        )
    }
    LaunchedEffect(draft, saveFailed) { draft.saveFailed(saveFailed) }
    LaunchedEffect(draft, stored) { draft.stored(stored) }
    DisposableEffect(draft) { onDispose { draft.flush() } }
    // Leaving the app (Home, the app-lock swap, a swipe-kill after ON_STOP) saves too: onDispose may never come (#268).
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { draft.flush() }
    return draft
}

/**
 * The save for a draft that belongs to [ownerKey] (C121).
 *
 * While the screen still shows that recording the latest callback is used, so a callback re-made by
 * recomposition keeps working. Once the screen has moved to another recording ([currentKey] differs) the
 * draft's last flush must still land on its own recording, so it goes through [ownerSave], the callback
 * the draft was created with. The latest callback by then points at the NEW recording and would write
 * the old note under it.
 */
internal fun ownerBoundSave(
    ownerKey: Any?,
    currentKey: () -> Any?,
    ownerSave: (String) -> Unit,
    latestSave: () -> (String) -> Unit,
): (String) -> Unit = { text ->
    if (currentKey() == ownerKey) latestSave()(text) else ownerSave(text)
}
