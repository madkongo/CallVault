/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.UploadLeases
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException

/**
 * The one place that answers "may I touch X" (BabApps #582, design D2). The protected set P is the names in every run journal on
 * disk ([RunJournal]), mirrored here: loaded from disk on the first query, then kept current by [RunJournal], its only writer.
 *
 * - A held name: the exact name or the same base name (so `X.md` and `X.json` follow `X.m4a`), [AfterCallPolicy.isHeldFile].
 * - UNKNOWN when the folder exists but cannot be listed, or a journal file cannot be read (D16 case 1): every site keeps. The load is
 *   retried on the next query, at most once per [RETRY_MS]; from [TELL_AFTER_MS] the Home card says so; the first good load after it
 *   writes `GUARD_RECOVERED` and runs the Drive catch-up once (N8). A missing folder is an empty P (N1).
 * - A journal read whole that has no header is quarantined as `.bad` (unless a live run in this process owns it), and every `#name` line it
 *   still holds stays protected for as long as the file exists (D16 case 2).
 * - The callers ask inside `RecordingDeleter.withDeleteLock` and act in the same critical section.
 */
object MergeGuard {

    enum class Verdict { FREE, HELD, UNKNOWN }

    /** What a caller is about to do; the held line carries it as a word. Only [STAMP] may pass a draining claim, with its lease (F7). */
    enum class Act { STAMP, DEVICE_DELETE, TRASH, DELETE, RENAME, RETENTION, RESCAN, UPLOAD, WORK, OPEN }

    internal const val RETRY_MS = 5_000L
    internal const val TELL_AFTER_MS = 10 * 60_000L
    internal const val HELD_LINE_WINDOW_MS = 10 * 60_000L
    private const val MAX_LOAD_RACES = 3

    /** One journal file as the mirror sees it. */
    internal class View(val names: Set<String>, val pendingOutput: String?, val damaged: Boolean)

    private val lock = Any()
    private val loadMutex = Mutex()
    private var mirror: Map<String, View>? = null
    private var loadedFor: String? = null // the files folder [mirror] was read from: one per app, a new one per unit test
    private var generation = 0L
    private var lastTry: Long? = null
    private var firstFailure: Long? = null
    private var lastUnreadableLine: Long? = null
    private val heldLines = HashMap<Act, Pair<Long, Int>>()

    private val _protected = MutableStateFlow<Set<String>>(emptySet())
    private val _pending = MutableStateFlow<Set<String>>(emptySet())
    private val _unreadable = MutableStateFlow(false)
    private val _damaged = MutableStateFlow<List<String>>(emptyList())

    /** The names held now, for the list (Merge, Un-merge and Delete are not offered on them) and the Home card's re-list (kotlin L4, L6). */
    val protectedNames: StateFlow<Set<String>> = _protected.asStateFlow()

    /** Merge outputs whose journal is below CATALOGUED: hidden everywhere until the merge is whole (D17). */
    val pendingOutputs: StateFlow<Set<String>> = _pending.asStateFlow()

    /** True from [TELL_AFTER_MS] after the first failed load until a load succeeds: the Home card's UNREADABLE row. */
    val unreadable: StateFlow<Boolean> = _unreadable.asStateFlow()

    /** The quarantined (or unquarantinable) journal files, by file name: the Home card's DAMAGED rows. */
    val damagedFiles: StateFlow<List<String>> = _damaged.asStateFlow()

    /** Test seams for the world: the folder listing, a file read, the clock and the catch-up kick. */
    internal var listFolder: (File) -> Array<File>? = { it.listFiles() }
    internal var readFile: (File) -> String = { it.readText() }
    internal var now: () -> Long = { SystemClock.elapsedRealtime() }
    internal var onRecovered: (Context) -> Unit = { com.baba.callvault.system.storage.DriveCatchUpWorker.runNow(it) }

    /** The protected set at one moment, for a caller that judges many names (the rescan plan, a seed batch). */
    class Snapshot internal constructor(val names: Set<String>) {
        fun holds(name: String): Boolean = AfterCallPolicy.isHeldFile(name, names)
    }

    /** P now, or null when it cannot be read (UNKNOWN: keep). */
    suspend fun snapshot(context: Context): Snapshot? = load(context)?.let { Snapshot(namesOf(it)) }

    /** The verdict for [name]; see the class comment. [lease]: the caller's own upload lease, which lets a STAMP pass a draining claim. */
    suspend fun verdict(context: Context, name: String, act: Act = Act.DELETE, lease: UploadLeases.Lease? = null): Verdict {
        val p = load(context) ?: return Verdict.UNKNOWN
        if (!AfterCallPolicy.isHeldFile(name, namesOf(p))) return Verdict.FREE
        if (act == Act.STAMP && lease != null && sameBase(lease.name, name) && CallBusy.phaseOf(name) == CallBusy.Phase.DRAINING) return Verdict.FREE
        return Verdict.HELD
    }

    /**
     * True when [name] must be left alone now (HELD or UNKNOWN). Writes `HELD_SKIPPED(action, suppressed)` at most once per action per
     * [HELD_LINE_WINDOW_MS], with the number of refusals suppressed since the last line, so a parked journal met by every rescan stays quiet.
     */
    suspend fun refuse(context: Context, name: String, act: Act, lease: UploadLeases.Lease? = null): Boolean {
        val v = verdict(context, name, act, lease)
        if (v == Verdict.FREE) return false
        heldLine(context, act)
        return true
    }

    /**
     * A predicate for a caller that judges many names at one moment (a pre-filter, the rescan plan): true for a held name, and true for
     * every name when P cannot be read (UNKNOWN: keep).
     */
    suspend fun heldPredicate(context: Context): (String) -> Boolean = snapshot(context)?.let { s -> { name: String -> s.holds(name) } } ?: { _: String -> true }

    /** Tells that [act] skipped held names, under the same suppression as [refuse]. */
    fun noteHeld(context: Context, act: Act) = heldLine(context, act)

    /** Runs [block] under the delete lock unless [name] is held: one critical section for the check and the act. Null when held. */
    suspend fun <T> unlessHeld(context: Context, name: String, act: Act, lease: UploadLeases.Lease? = null, block: suspend () -> T): T? =
        com.baba.callvault.data.recordings.RecordingDeleter.withDeleteLock { if (refuse(context, name, act, lease)) null else block() }

    private fun heldLine(context: Context, act: Act) {
        val t = now()
        val line = synchronized(lock) {
            val (last, suppressed) = heldLines[act] ?: (null to 0)
            if (last != null && t - last < HELD_LINE_WINDOW_MS) {
                heldLines[act] = last to suppressed + 1
                null
            } else {
                heldLines[act] = t to 0
                SafeLine.of(UnMergeLines.HELD_SKIPPED, Arg.code(act), Arg.count(suppressed))
            }
        }
        line?.let { l -> runCatching { CallEndLog.record(context, l) } }
    }

    /** Called by [RunJournal] after every successful write. */
    internal fun onWritten(fileName: String, j: RunJournal.Journal) = synchronized(lock) {
        generation++
        mirror?.let { mirror = it + (fileName to View(j.nameSet, j.pendingOutput, damaged = false)) }
        publish()
    }

    /** Called by [RunJournal] after a journal file is removed. */
    internal fun onDeleted(fileName: String) = synchronized(lock) {
        generation++
        mirror?.let { mirror = it - fileName }
        publish()
    }

    /** The names of every journal file now, by file name (loads when needed); null when unreadable. For the Home card. */
    internal suspend fun views(context: Context): Map<String, View>? = load(context)

    /** Forgets the mirror, as a new process would (tests; never called by the app). */
    internal fun resetForTest() = synchronized(lock) {
        mirror = null
        loadedFor = null
        generation++
        lastTry = null
        firstFailure = null
        lastUnreadableLine = null
        heldLines.clear()
        _protected.value = emptySet()
        _pending.value = emptySet()
        _unreadable.value = false
        _damaged.value = emptyList()
    }

    private fun namesOf(p: Map<String, View>): Set<String> = p.values.flatMapTo(HashSet()) { it.names }

    private fun publish() {
        val m = mirror ?: return
        _protected.value = namesOf(m)
        _pending.value = m.values.mapNotNullTo(HashSet()) { it.pendingOutput }
        _damaged.value = m.filterValues { it.damaged }.keys.sorted()
    }

    private suspend fun load(context: Context): Map<String, View>? {
        current(context.filesDir.path)?.let { return it }
        return loadMutex.withLock { loadLocked(context) }
    }

    /** The mirror when it was read from [dir]; a mirror of another folder is forgotten (never happens in the app, which has one). */
    private fun current(dir: String): Map<String, View>? = synchronized(lock) {
        if (mirror != null && loadedFor != dir) {
            mirror = null
            generation++
            lastTry = null
            firstFailure = null
        }
        mirror
    }

    private suspend fun loadLocked(context: Context): Map<String, View>? {
        current(context.filesDir.path)?.let { return it }
        val t = now()
        val last = synchronized(lock) { lastTry }
        if (last != null && t - last < RETRY_MS) return null.also { tellUnreadable(context, t) }
        synchronized(lock) { lastTry = t }
        repeat(MAX_LOAD_RACES) {
            val loaded = try {
                // Inside the load, under its lock (N7): no P query is answered before the old journals are in.
                OldJournalImport.run(context) { line -> runCatchingSuspend { CallEndLog.record(context, line) } }
                val gen0 = synchronized(lock) { generation }
                readFolder(context) to gen0
            } catch (e: IOException) {
                synchronized(lock) { if (firstFailure == null) firstFailure = t }
                tellUnreadable(context, t)
                return null
            }
            val recovered = synchronized(lock) {
                if (generation != loaded.second) return@synchronized null
                mirror = loaded.first
                loadedFor = context.filesDir.path
                publish()
                val since = firstFailure
                firstFailure = null
                lastUnreadableLine = null
                _unreadable.value = false
                since ?: -1L
            } ?: return@repeat
            if (recovered >= 0L) {
                runCatchingSuspend { CallEndLog.record(context, SafeLine.of(UnMergeLines.GUARD_RECOVERED, Arg.count(minutes(t - recovered)))) }
                runCatchingSuspend { onRecovered(context) }
            }
            return loaded.first
        }
        return null
    }

    /** From [TELL_AFTER_MS] after the first failure: the card row, and `GUARD_UNREADABLE(minutes)` once per [TELL_AFTER_MS]. */
    private fun tellUnreadable(context: Context, t: Long) {
        val line = synchronized(lock) {
            val since = firstFailure ?: return
            if (t - since < TELL_AFTER_MS) return
            _unreadable.value = true
            val last = lastUnreadableLine
            if (last != null && t - last < TELL_AFTER_MS) return
            lastUnreadableLine = t
            SafeLine.of(UnMergeLines.GUARD_UNREADABLE, Arg.count(minutes(t - since)))
        }
        runCatching { CallEndLog.record(context, line) }
    }

    private fun minutes(ms: Long) = (ms / 60_000L).toInt()

    /** One listing and a read of each file. Throws [IOException] for a listing or a read that failed (UNKNOWN, never "empty"). */
    private fun readFolder(context: Context): Map<String, View> {
        val dir = RunJournal.folder(context.filesDir)
        if (!dir.exists()) return emptyMap()
        val files = listFolder(dir) ?: throw IOException("the journal folder could not be listed")
        val out = HashMap<String, View>()
        val live = CallBusy.liveJournalFiles()
        for (f in files.sortedBy { it.name }) {
            if (f.name.endsWith(RunJournal.TEMP_SUFFIX)) continue
            // A file removed between the listing and its read is simply gone (a run ended meanwhile); any other read failure is UNKNOWN.
            val text = try {
                readFile(f)
            } catch (e: java.io.FileNotFoundException) {
                if (f.exists()) throw e else continue
            }
            when {
                f.name.endsWith(RunJournal.BAD_SUFFIX) -> out[f.name] = View(damagedNames(text), null, damaged = true)
                f.name.endsWith(RunJournal.SUFFIX) -> when (val r = RunJournal.parse(text)) {
                    is RunJournal.Read.Ok -> out[f.name] = View(r.journal.nameSet, r.journal.pendingOutput, damaged = false)
                    is RunJournal.Read.Damaged -> if (f.name !in live) out += quarantine(context, f, r.names)
                }
            }
        }
        return out
    }

    private fun damagedNames(text: String): Set<String> = when (val r = RunJournal.parse(text)) {
        is RunJournal.Read.Damaged -> r.names
        is RunJournal.Read.Ok -> r.journal.nameSet
    }

    /** D16 case 2: renamed `<file>.bad`, its parsable names kept held; a rename that fails keeps the file where it is, treated the same. */
    private fun quarantine(context: Context, f: File, names: Set<String>): Pair<String, View> {
        runCatching { CallEndLog.record(context, SafeLine.of(UnMergeLines.RUNNING_JOURNAL_UNREADABLE)) }
        val bad = File(f.parentFile, f.name + RunJournal.BAD_SUFFIX)
        val moved = runCatching { f.renameTo(bad) }.getOrDefault(false)
        if (!moved) runCatching { CallEndLog.record(context, SafeLine.of(UnMergeLines.JOURNAL_QUARANTINE_FAILED)) }
        return (if (moved) bad.name else f.name) to View(names, null, damaged = true)
    }

    private fun sameBase(a: String, b: String) = a.substringBeforeLast('.', a) == b.substringBeforeLast('.', b)
}
