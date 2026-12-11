/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.baba.callvault.ProcessScope
import com.baba.callvault.data.AfterCallPrefs
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.search.NumberSearch
import com.baba.callvault.services.recording.aftercall.AfterCallDecision
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.ui.theme.CallVaultTheme
import com.baba.callvault.utils.HomeRegion
import com.baba.callvault.utils.runCatchingSuspend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The calls waiting for a keep-or-delete answer, as a full screen in the app's own theme (owner's option A, 2.5.2; it replaced an
 * AlertDialog that sat outside the theme and drew light purple on a dark phone). Opened by "Also ask when I open CallVault" on every
 * entry into the foreground ([WaitlistOnOpen]), only inside the unlocked app.
 *
 * Search, filter and sort only change what is SHOWN. Keep and Delete act on the selected rows that are shown (nothing, while the
 * selection is all hidden), else on every shown row, and the button says which ([WaitlistBulk]); a row a filter hides is never
 * answered, and a Delete on the shown rows leaves starred, tagged and noted calls out. A Delete changes nothing in the store: the
 * row reads "Recording deleted · Undo" and its notification stays, and the delete is committed after the 10 s Undo window or when
 * the screen closes ([WaitingListModel]). Every Keep, Delete and confirm button refuses a tap another app's window covered
 * ([ObscuredTouch]) and the first 600 ms of taps; every Delete re-checks the phone lock. The answers go through [AfterCallDecision],
 * which holds the per-call claim and the "too late" refusals.
 */
@Composable
internal fun WaitlistScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { AppPreferences(context) }
    val themeMode = remember { prefs.getThemeMode() }
    val dynamicColor = remember { prefs.isDynamicColorEnabled() }
    val dark = when (themeMode) {
        AppPreferences.ThemeMode.LIGHT -> false
        AppPreferences.ThemeMode.DARK -> true
        AppPreferences.ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    CallVaultTheme(darkTheme = dark, dynamicColor = dynamicColor) { WaitlistHost(onClose) }
}

/** What the store said at the last read; re-read on every store change, so losing it on recreation only re-reads it. */
private data class WaitlistRows(val rows: List<WaitCall> = emptyList(), val explain: WaitExplain? = null, val loaded: Boolean = false)

private val UiSaver = Saver<WaitlistUi, ArrayList<String>>(save = { it.encode() }, restore = { WaitlistUi.decode(it) })

private val NO_NUMBERS = NumberSearch.Context(HomeRegion(null, HomeRegion.Source.NONE), null, null)

private const val MINUTE_MS = 60_000L

@Composable
private fun WaitlistHost(onClose: () -> Unit) {
    val context = LocalContext.current
    val data by rememberWaitlistRows(context)
    val uiState = rememberSaveable(stateSaver = UiSaver) { mutableStateOf(WaitlistUi()) }
    val committing = WaitlistCommits.names
    val openedAt = rememberSaveable { SystemClock.elapsedRealtime() }
    val actions = remember { WaitlistActions(context, uiState, committing, openedAt, onClose) }
    val ui = uiState.value
    val numbers = rememberNumbers(context, ui.view.query)
    val now = rememberMinuteClock()
    val shown = remember(data.rows, ui.view, numbers) { WaitlistQuery.shown(data.rows, ui.view, numbers) }
    val keep = remember(shown, ui.selected, ui.marks, data.rows) {
        val marked = ui.marks.pending.keys
        WaitlistBulk.target(shown, ui.selected, marked, data.rows.count { it.name !in marked })
    }
    val delete = remember(keep, shown) { WaitlistBulk.deleteTarget(keep, shown) }

    // Keyed on the whole read, run only on a real one: the first frame after a rotation has no rows yet (review r1 H1).
    LaunchedEffect(data) { actions.onRows(data.rows, data.loaded) }
    LaunchedEffect(ui.marks.pending) { actions.commitWhenDue() }
    LaunchedEffect(data, ui.marks) {
        val undecided = data.rows.count { it.name !in ui.marks.pending }
        if (WaitingListModel.shouldClose(data.loaded, undecided, ui.marks.pending.size)) actions.closedEmpty()
    }
    CommitOnScreenGone(actions)
    BackHandler { actions.leave(WaitlistClose.BACK) }

    WaitlistLayout(
        state = WaitlistLayoutState(
            ui = ui, all = data.rows.size, shown = shown, explain = data.explain, loaded = data.loaded, keep = keep, delete = delete,
            committing = committing.value, nowMs = now,
        ),
        actions = actions,
    )
    ui.confirm?.let { WaitlistDeleteConfirm(it, actions) }
}

/** The store's rows, re-read off the main thread whenever the store changes. Marks the screen open for the call-end pop-up. */
@Composable
private fun rememberWaitlistRows(context: Context): State<WaitlistRows> {
    var version by remember { mutableIntStateOf(0) }
    val state = remember { mutableStateOf(WaitlistRows()) }
    // Held in a remembered field: SharedPreferences keeps listeners weakly.
    val listener = remember { SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> version++ } }
    DisposableEffect(Unit) {
        AfterCallDecisions.registerListener(context, listener)
        AfterCallWaitingState.isOpen = true
        onDispose {
            AfterCallDecisions.unregisterListener(context, listener)
            AfterCallWaitingState.isOpen = false
        }
    }
    LaunchedEffect(version) {
        val known = state.value.rows.associateBy { it.name }
        val read = withContext(Dispatchers.IO) {
            runCatchingSuspend { withKept(context, readRows(context, known)) to readExplain(context) }
                .onFailure { logReadFailed(context, it) }.getOrNull()
        }
        // A failed read keeps what is on screen; an unknown is never shown as "nothing waiting", so the screen does not close on it.
        if (read != null) state.value = WaitlistRows(read.first, read.second, loaded = true)
    }
    return state
}

/** The number library, built off the main thread the first time a number is typed (a name search never builds it). */
@Composable
private fun rememberNumbers(context: Context, query: String): NumberSearch.Context {
    val isNumber = NumberSearch.isNumberQuery(query.trim())
    var loaded by remember { mutableStateOf<NumberSearch.Context?>(null) }
    LaunchedEffect(isNumber) {
        if (isNumber && loaded == null) loaded = withContext(Dispatchers.IO) { runCatchingSuspend { numberContext(context) }.getOrNull() }
    }
    return loaded ?: NO_NUMBERS
}

/** The wall clock, once a minute, for each row's "Decided in". */
@Composable
private fun rememberMinuteClock(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(MINUTE_MS)
            now = System.currentTimeMillis()
        }
    }
    return now
}

/**
 * The Deletes handed to the store and still running there. Process-wide, not saved: the commit job runs on [ProcessScope] and outlives
 * a rotation, so the new screen must still see it as handed over (no Undo, no second commit; review r1 kt-M1); a process death ends the
 * job too, and the restored marks are then committed again (a repeated delete of the same call is a no-op). Main thread only.
 */
internal object WaitlistCommits {
    val names: MutableState<Set<String>> = mutableStateOf(emptySet())
}

/**
 * The screen went away without a close button (the app lock replaced it; a plain Home press does not dispose it, and there the 10 s
 * timer commits): marks still waiting out their Undo are committed, as "when the screen closes" says. Not on a rotation or a theme change, which keep the marks (they are saved).
 */
@Composable
private fun CommitOnScreenGone(actions: WaitlistActions) {
    val context = LocalContext.current
    val current by rememberUpdatedState(actions)
    DisposableEffect(Unit) {
        onDispose { if (context.findActivity()?.isChangingConfigurations != true) current.commitLeftovers() }
    }
}

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

/**
 * The screen's answers. Main thread. Store work runs on [ProcessScope] (IO), never on the main thread, and outlives the screen, so a
 * Keep or a commit tapped just before the screen closes still happens.
 */
internal class WaitlistActions(
    context: Context,
    private val ui: MutableState<WaitlistUi>,
    private val committing: MutableState<Set<String>>,
    private val openedAt: Long,
    private val onClose: () -> Unit,
) {
    /** The application context: the store work below outlives the screen, and must not hold the activity. */
    private val context: Context = context.applicationContext
    val obscured = ObscuredTouch.Tracker()
    private var closed = false

    private fun tapOk(): Boolean = WaitingListModel.acceptsTap(openedAt, SystemClock.elapsedRealtime())

    private fun refused(answer: ObscuredTouch.Answer): Boolean = obscured.lastGestureObscured.also { if (it) ObscuredTouch.refuse(context, answer) }

    fun setView(view: WaitView) {
        ui.value = ui.value.copy(view = view)
    }

    fun toggle(name: String) {
        val s = ui.value.selected
        ui.value = ui.value.copy(selected = if (name in s) s - name else s + name)
    }

    fun toggleAll(shown: List<WaitCall>) {
        val u = ui.value
        ui.value = u.copy(selected = WaitlistBulk.toggleAll(shown, u.selected, u.marks.pending.keys))
    }

    fun keep(target: BulkTarget) {
        if (!tapOk() || target.names.isEmpty()) return
        if (refused(if (target.scope == BulkScope.SELECTED) ObscuredTouch.Answer.LIST_KEEP else ObscuredTouch.Answer.LIST_KEEP_ALL)) return
        ui.value = ui.value.copy(selected = ui.value.selected - target.names.toSet())
        ProcessScope.scope.launch { keepNames(context, target.names, target.scope) }
    }

    fun delete(target: BulkTarget) {
        if (!tapOk() || target.names.isEmpty() || isLocked(context)) return
        if (refused(if (target.scope == BulkScope.SELECTED) ObscuredTouch.Answer.LIST_DELETE else ObscuredTouch.Answer.LIST_DELETE_ALL)) return
        if (WaitlistBulk.needsConfirm(target)) ui.value = ui.value.copy(confirm = target) else mark(target)
    }

    /** The "Delete N recordings?" confirmation: it acts on exactly the names it was opened for. */
    fun confirmDelete() {
        if (refused(ObscuredTouch.Answer.LIST_DELETE_ALL)) return
        val target = ui.value.confirm ?: return
        ui.value = ui.value.copy(confirm = null)
        if (isLocked(context)) return
        mark(target)
    }

    fun cancelConfirm() {
        ui.value = ui.value.copy(confirm = null)
    }

    private fun mark(target: BulkTarget) {
        val now = SystemClock.elapsedRealtime()
        val u = ui.value
        val marks = if (target.names.size == 1) u.marks.delete(target.names.first(), now) else u.marks.deleteAll(target.names, now)
        ui.value = u.copy(marks = marks, selected = u.selected - target.names.toSet())
        ProcessScope.scope.launch { logBulk(context, WaitlistStep.DELETE_MARKED, target.names.size, target.scope) }
    }

    /** Refused once the delete is handed to the store: the row must not come back while its delete runs. */
    fun undo(name: String) {
        if (name in committing.value) return
        ui.value = ui.value.copy(marks = ui.value.marks.undo(name))
        ProcessScope.scope.launch { logStep(context, WaitlistStep.UNDO, 1) }
    }

    fun undoAll() {
        val undoable = ui.value.marks.batch.filter { it !in committing.value }
        val n = undoable.size
        ui.value = ui.value.copy(marks = undoable.fold(ui.value.marks) { m, name -> m.undo(name) })
        ProcessScope.scope.launch { logStep(context, WaitlistStep.UNDO_ALL, n) }
    }

    /**
     * Drops marks and selections of calls that left the store by themselves, and finished commits. Only after a real read ([loaded]):
     * before it the rows are an empty placeholder, and the marks and selection a rotation restored must stay.
     */
    fun onRows(rows: List<WaitCall>, loaded: Boolean) {
        if (!loaded) return
        val present = rows.mapTo(HashSet()) { it.name }
        val u = ui.value
        ui.value = u.copy(marks = u.marks.onlyIn(present), selected = u.selected.filterTo(LinkedHashSet()) { it in present })
        committing.value = committing.value.filterTo(HashSet()) { it in present }
    }

    /** The Undo window: a mark is committed when its ten seconds are up. Runs in the screen's LaunchedEffect. */
    suspend fun commitWhenDue() {
        while (true) {
            val open = WaitingListModel(ui.value.marks.pending.filterKeys { it !in committing.value })
            val wait = open.nextDueInMs(SystemClock.elapsedRealtime()) ?: return
            delay(wait)
            val due = open.due(SystemClock.elapsedRealtime())
            if (due.isNotEmpty()) commit(due)
        }
    }

    /** Commits the marks of [names] (the real delete), once each; the row leaves when the store says so. */
    private fun commit(names: Collection<String>): Int {
        val fresh = names.filter { it !in committing.value }
        if (fresh.isEmpty()) return 0
        committing.value = committing.value + fresh
        ProcessScope.scope.launch {
            val failed = commitDeletes(context, fresh)
            // A delete that threw is no longer handed over: its row keeps "Undo", and the next commit tries again.
            if (failed.isNotEmpty()) withContext(Dispatchers.Main) { committing.value = committing.value - failed }
        }
        return fresh.size
    }

    /** Later, the close button or Back: the Deletes chosen are committed first, then what still waits is asked in the shade. */
    fun leave(how: WaitlistClose) {
        if (closed) return
        closed = true
        val committed = commit(ui.value.marks.pending.keys.toList())
        ProcessScope.scope.launch {
            logClosed(context, how, committed)
            runIoLogged(context) { AfterCallDecision.askByNotification(context) }
        }
        onClose()
    }

    /**
     * Later, with when to ask again. The time is stored (main thread, apply) before the screen closes, so the on-open look of the
     * next entry already sees it. NEXT_OPEN clears an earlier snooze: it is today's Later. Then it closes like [leave].
     */
    fun later(choice: WaitlistSnooze) {
        if (closed) return
        val now = System.currentTimeMillis()
        val until = choice.untilMs(now, java.time.ZoneId.systemDefault())
        runIoLogged(context) { AfterCallPrefs.setWaitlistSnoozeUntilMs(context, until) }
        val minutes = if (until == 0L) 0 else ((until - now) / MINUTE_MS).toInt()
        ProcessScope.scope.launch { logSnoozed(context, choice, minutes) }
        leave(WaitlistClose.LATER)
    }

    /** Nothing is undecided and no Undo is pending: the screen closes by itself. */
    fun closedEmpty() {
        if (closed) return
        closed = true
        ProcessScope.scope.launch { logClosed(context, WaitlistClose.NOTHING_LEFT, 0) }
        onClose()
    }

    fun commitLeftovers() {
        if (closed) return
        val committed = commit(ui.value.marks.pending.keys.toList())
        if (committed > 0) ProcessScope.scope.launch { logClosed(context, WaitlistClose.SCREEN_GONE, committed) }
    }
}
