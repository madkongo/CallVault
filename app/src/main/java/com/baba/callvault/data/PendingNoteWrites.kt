/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.annotation.SuppressLint
import android.content.Context
import com.baba.callvault.utils.DurablePrefs
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * The note journal (G11-A, #268 M5, r2 #5): `(name, text, attempt)` for every note save from the moment it is made until the
 * same text is in Room, and for a save whose Room write failed. Retried at the next app start, the next ON_START and the
 * next successful write. Prefs, not a table, on purpose: it must hold exactly when the database cannot (SQLiteFull).
 * Per-device state: G09 keeps it out of settings export.
 *
 * Every write is a `commit()`; when even that fails (a full disk) the text is held in memory for the life of the process
 * and retried the same way. Every write runs on ONE journal dispatcher ([journal], a single-lane IO dispatcher), in the order
 * it was asked for; the main thread only hands work to it and never waits (r3). The window between "typed" and "on disk" is
 * then the time that one lane takes to run a commit: milliseconds, like the Room upsert it guards; the UI keeps the text meanwhile.
 */
@DurablePrefs(offMain = "every write runs on PendingNoteWrites.journal, a single-lane Dispatchers.IO dispatcher; UserWrites.note only launches onto it")
internal object PendingNoteWrites {

    /** The journal lane: one write at a time, in order. Not a new thread: a parallelism-1 view of Dispatchers.IO. */
    private val journal = kotlinx.coroutines.Dispatchers.IO.limitedParallelism(1)

    /** Journals [entry] on the lane without waiting (the main thread's call). */
    fun journalAsync(context: Context, entry: Entry) {
        com.baba.callvault.ProcessScope.scope.launch(journal) {
            // put() never throws (its commit is wrapped); a JSON failure is logged, never a crash.
            com.baba.callvault.utils.runCatchingSuspend { put(context, entry) }.onFailure {
                com.baba.callvault.system.diagnostics.CallEndLog.record(context, SafeLine.of(LibraryLines.NOTE_JOURNAL_WRITE_FAILED, Arg.cls(it)))
            }
        }
    }

    /** Runs [block] on the journal lane, after every journal write asked for before it. */
    suspend fun <T> onJournal(block: () -> T): T = kotlinx.coroutines.withContext(journal) { block() }

    const val PREFS_NAME = "pending_note_writes"
    private const val FIELD_TEXT = "text"
    private const val FIELD_ATTEMPT = "attempt"

    data class Entry(val name: String, val text: String, val attempt: Int)

    /** Entries whose prefs commit failed, held for the life of the process. */
    private val inMemory = ConcurrentHashMap<String, Entry>()

    /** Stores [entry], replacing any older text for the name. False when only the in-memory copy holds it. */
    @Synchronized
    fun put(context: Context, entry: Entry): Boolean {
        val value = JSONObject().put(FIELD_TEXT, entry.text).put(FIELD_ATTEMPT, entry.attempt).toString()
        val committed = commit(context) { putString(entry.name, value) }
        if (committed) inMemory.remove(entry.name) else inMemory[entry.name] = entry
        return committed
    }

    /** Drops [name]'s entry only while it still holds [text]: a newer edit journaled meanwhile stays. */
    @Synchronized
    fun dropIfSame(context: Context, name: String, text: String) {
        if (current(context, name)?.text == text) drop(context, name)
    }

    /** Records a failed attempt for [entry] only while the journal still holds its text. */
    @Synchronized
    fun replaceIfSame(context: Context, entry: Entry) {
        if (current(context, entry.name)?.text == entry.text) put(context, entry)
    }

    private fun current(context: Context, name: String): Entry? = all(context).firstOrNull { it.name == name }

    /** Drops [name]'s entry: its write succeeded, a newer edit replaced it, or the recording is gone. */
    @Synchronized
    fun drop(context: Context, name: String) {
        inMemory.remove(name)
        if (prefs(context).contains(name)) commit(context) { remove(name) }
    }

    /** Every entry, the in-memory ones winning. An entry that cannot be parsed is skipped (and kept for a later look). */
    fun all(context: Context): List<Entry> {
        val stored = runCatching { prefs(context).all }.getOrDefault(emptyMap<String, Any?>()).mapNotNull { (name, raw) ->
            runCatching {
                val json = JSONObject(raw as String)
                Entry(name, json.getString(FIELD_TEXT), json.optInt(FIELD_ATTEMPT, 1))
            }.getOrNull()
        }.associateBy { it.name }
        return (stored + inMemory).values.toList()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @SuppressLint("ApplySharedPref") // Deliberate: the entry must survive process death; called on IO only.
    private inline fun commit(context: Context, block: android.content.SharedPreferences.Editor.() -> Unit): Boolean =
        runCatching { prefs(context).edit().apply(block).commit() }.getOrDefault(false)
}
