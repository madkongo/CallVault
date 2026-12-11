/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import android.app.KeyguardManager
import android.content.Context
import com.baba.callvault.R
import com.baba.callvault.data.AfterCallPrefs
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.search.NumberSearch
import com.baba.callvault.data.settings.DistributionFreeze
import com.baba.callvault.services.recording.aftercall.AfterCallDecision
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.services.recording.aftercall.AfterCallEngagement
import com.baba.callvault.services.recording.aftercall.AfterCallText
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.transcription.ContactNameResolver
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.NumberDataWarmup
import com.baba.callvault.utils.PhoneNumberManager
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines

/**
 * The waiting-calls screen's reads and answers, off the main thread. Every answer goes through [AfterCallDecision], which owns the
 * per-call claim, the re-check inside the delete lock and the "too late" refusals; nothing here touches a store entry directly.
 */

/** What the screen did, for the always-on line (an enum of ours: no name, no number). */
internal enum class WaitlistStep { KEEP, DELETE_MARKED, UNDO, UNDO_ALL, DELETE_COMMITTED }

/** How the screen was closed. */
internal enum class WaitlistClose { LATER, CLOSE_BUTTON, BACK, NOTHING_LEFT, SCREEN_GONE }

private const val TAG = "CV:AfterCall"

/**
 * The calls still waiting (no Delete committed), oldest first. [known] carries what an earlier read already learned per name (who,
 * the length, the start), so a store change costs one store read, not a contact lookup and a container read per row again. The
 * time left is always computed fresh, from the setting the unanswered check uses.
 */
internal fun readRows(context: Context, known: Map<String, WaitCall> = emptyMap()): List<WaitCall> {
    val eff = AfterCallDecision.effectiveChoice(context)
    val frozen = DistributionFreeze.active(context)
    val since = AfterCallPrefs.sinceMs(context)
    val now = System.currentTimeMillis()
    return AfterCallDecisions.all(context).filterNot { it.deleteRequested }.sortedBy { it.askedAt }.map { held ->
        val decideAt = WaitlistTiming.decideAtMs(eff, frozen, held.askedAt, held.shownAt, held.shownHwm, since, now)
        (known[held.displayName] ?: describe(context, held)).copy(decideAtMs = decideAt)
    }
}

/**
 * [rows] with how the user engaged with each (starred, marked, tagged, noted, transcribed), read fresh on every store read: the user
 * can star a call in the library while it waits. A Delete on the shown rows leaves these out. Up to five lookups per row; IO only.
 */
internal suspend fun withKept(context: Context, rows: List<WaitCall>): List<WaitCall> =
    rows.map { it.copy(kept = AfterCallEngagement.kind(context, it.name)) }

/** Who, which way, when and how long: from the file name, one contact lookup and one container read. Blocking. */
private fun describe(context: Context, held: AfterCallDecisions.Held): WaitCall {
    val name = held.displayName
    val parsed = runCatching { RecordingsRepository.parseName(name) }.getOrNull()
    val number = parsed?.number?.takeIf { it.isNotBlank() }
        ?: parsed?.contactName?.takeIf { RecordingsRepository.looksLikePhoneNumber(it) }
    val resolved = runCatching { ContactNameResolver.nameFor(context, name) }.getOrNull()?.takeIf { it.isNotBlank() }
    return WaitCall(
        name = name,
        who = resolved?.takeUnless { RecordingsRepository.looksLikePhoneNumber(it) },
        number = number,
        app = parsed?.voipApp?.takeIf { it.isNotBlank() },
        direction = when (parsed?.direction) {
            RecordingDirection.INCOMING -> WaitDirection.INCOMING
            RecordingDirection.OUTGOING -> WaitDirection.OUTGOING
            null -> null
        },
        startedAtMs = parsed?.startedAtMillis?.takeIf { it > 0L } ?: held.askedAt,
        durationMs = AfterCallText.durationOf(context, held),
        decideAtMs = null,
    )
}

/** The number library and home region the library search uses ([NumberSearch]). Built only when a number is typed. Blocking. */
internal fun numberContext(context: Context): NumberSearch.Context {
    val util = runCatching { PhoneNumberManager.getInstance(context).phoneUtil }.getOrNull()
    return NumberSearch.contextFor(util, NumberDataWarmup.cachedRegion())
}

/** What the one explanation line says, from the same setting the check reads. */
internal fun readExplain(context: Context): WaitExplain =
    WaitlistTiming.explain(AfterCallDecision.effectiveChoice(context), DistributionFreeze.active(context))

/**
 * Commits the Deletes the user chose (after their Undo window, or when the screen closed): the real delete is scheduled and the
 * question notification goes. Nothing here touches a name that is not in [names]. A delete the timeout already owns is refused
 * inside [AfterCallDecision.delete] (the call is being deleted anyway). Returns the names whose delete threw (logged), so the screen
 * stops treating them as handed over.
 */
internal fun commitDeletes(context: Context, names: Collection<String>): Set<String> {
    if (names.isEmpty()) return emptySet()
    val failed = names.filterTo(HashSet()) { name ->
        runCatching { AfterCallDecision.delete(context, name, notify = false) }.onFailure { logFailure(context, it, WaitlistFailure.DELETE) }.isFailure
    }
    logStep(context, WaitlistStep.DELETE_COMMITTED, names.size - failed.size)
    return failed
}

/**
 * Keep for [names]: each through [AfterCallDecision.keepResult], so a Keep that lost to the timeout's claim is refused there. One
 * message for all of those (not one per call), and one always-on line with the counts.
 */
internal fun keepNames(context: Context, names: List<String>, scope: BulkScope) {
    if (names.isEmpty()) return
    logBulk(context, WaitlistStep.KEEP, names.size, scope)
    var kept = 0
    var timedOut = 0
    var gone = 0
    var failed = 0
    names.forEach { name ->
        when (runCatching { AfterCallDecision.keepResult(context, name) }.onFailure { logFailure(context, it, WaitlistFailure.KEEP) }.getOrNull()) {
            AfterCallDecision.KeepResult.KEPT -> kept++
            AfterCallDecision.KeepResult.ALREADY_DELETED_BY_TIMEOUT -> timedOut++
            AfterCallDecision.KeepResult.NOTHING_WAITING -> gone++
            null -> failed++
        }
    }
    if (timedOut > 0) AfterCallDecision.toast(context, R.string.after_call_already_deleted_by_timeout)
    record(context, SafeLine.of(CallLines.AFTERCALL_LIST_KEEP_RESULT, Arg.count(names.size), Arg.count(kept), Arg.count(timedOut), Arg.count(gone), Arg.count(failed)))
}

internal fun logStep(context: Context, step: WaitlistStep, count: Int) =
    record(context, SafeLine.of(CallLines.AFTERCALL_LIST_STEP, Arg.code(step), Arg.count(count)))

internal fun logBulk(context: Context, step: WaitlistStep, count: Int, scope: BulkScope) =
    record(context, SafeLine.of(CallLines.AFTERCALL_LIST_BULK, Arg.code(step), Arg.count(count), Arg.code(scope)))

internal fun logSnoozed(context: Context, choice: WaitlistSnooze, inMinutes: Int) =
    record(context, SafeLine.of(CallLines.AFTERCALL_LIST_SNOOZED, Arg.code(choice), Arg.count(inMinutes)))

internal fun logClosed(context: Context, how: WaitlistClose, committed: Int) =
    record(context, SafeLine.of(CallLines.AFTERCALL_LIST_CLOSED, Arg.code(how), Arg.count(committed)))

private fun record(context: Context, line: SafeLine) {
    runCatching { CallEndLog.record(context, line) }
}

internal fun isLocked(context: Context): Boolean =
    context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked ?: true

internal fun runIoLogged(context: Context, block: () -> Unit) {
    runCatching(block).onFailure { logFailure(context, it) }
}

/** What failed, for the always-on line (an enum of ours). */
internal enum class WaitlistFailure { READ, KEEP, DELETE, ASK_IN_SHADE }

/** A failed answer reaches the always-on log (its class only, never its message: it can carry a file name). */
private fun logFailure(context: Context, t: Throwable, what: WaitlistFailure = WaitlistFailure.ASK_IN_SHADE) {
    AppLogger.w(TAG, "A waiting-list step failed: ${t.javaClass.simpleName}")
    record(context, SafeLine.of(CallLines.AFTERCALL_LIST_FAILED, Arg.code(what), Arg.cls(t)))
}

internal fun logReadFailed(context: Context, t: Throwable) = logFailure(context, t, WaitlistFailure.READ)

/** Process-wide: true only while the screen is composed AND MainActivity is resumed (see MainActivity). Read by [AfterCallDecision.ask]. */
internal object AfterCallWaitingState {
    @Volatile
    @JvmField
    var isOpen: Boolean = false
}
