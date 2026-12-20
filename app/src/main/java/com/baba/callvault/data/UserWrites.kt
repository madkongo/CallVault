/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.baba.callvault.ProcessScope
import com.baba.callvault.R
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.transcripts.TagRepository
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.waveform.RecordingExtrasRepository
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CollectionLines
import com.baba.callvault.utils.safelog.templates.LibraryLines
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The process-level writer for user data launched from the UI (G11-A, #268, N2-043, CH04 and CH12).
 *
 * A composition's `rememberCoroutineScope()` is cancelled by the same recreation (rotation, theme, language, the app-lock
 * swap) that disposes the note field, so a save launched from `onDispose` never ran and the last words were lost. Here:
 * - every per-recording database write (notes, tags, flags, text deletes) goes into ONE strict FIFO with a single consumer,
 *   so two writes to one recording never land out of order (L10). Each item is one short Room write;
 * - slow follow-up work (the `.md` beside the audio, Drive) runs in [launchDurable], OUTSIDE the channel, so a folder
 *   listing never delays the next save;
 * - the entry points do not suspend and return at once, so `onDispose` can call them.
 *
 * Its scope is [ProcessScope] (the policy's "Process" row): detached from every screen on purpose, because outliving the
 * screen is the whole job (checklist 9 names this one). Failures log the class name only.
 */
object UserWrites {

    /**
     * What a write is about. [STOP] is reserved for G10-B's Stop sites (`launchDurable(STOP)`); [TRANSCRIBE] is the user's
     * Transcribe tap (G11-A2), whose row reset and enqueue must outlive the screen.
     */
    enum class Kind { NOTE, STAR, TAGS, TEXT_DELETE, STOP, TRANSCRIBE }

    /** Whether a recording is there for a note or tag write (M5, R2-M3). UNKNOWN is never "gone". */
    enum class Presence { GONE, PRESENT, UNKNOWN }

    private sealed interface Item {
        /** [name] null: a write about no single recording (a tag renamed everywhere). [copyKeys]: see [note]. */
        class Write(val kind: Kind, val name: String?, val copyKeys: Set<String>, val block: suspend () -> Unit) : Item
        class Note(val name: String, val text: String, val copyKeys: Set<String>, val attempt: Int) : Item
        class Barrier(val done: CompletableDeferred<Unit>) : Item
        object RetryPending : Item
    }

    private val handler = CoroutineExceptionHandler { _, e -> logFailure(null, "launch", e) }
    private val channel = Channel<Item>(Channel.UNLIMITED)

    @Volatile private var appContext: Context? = null

    @Volatile private var consumer: Job? = null

    /**
     * Saves [text] as [displayName]'s note (blank removes it). [copyKeys] are the document keys
     * ([RecordingDeleter.keyOf]) of the copies the page showed when the edit was made; a transcript-only note has none.
     */
    fun note(context: Context, displayName: String, text: String, copyKeys: Set<String> = emptySet()) {
        // Journaled before the Room write (r2 #5, r3): handed to the journal lane, which commits it ahead of the consumer's own
        // journal updates; the main thread never waits on disk. The next start retries anything still journaled.
        PendingNoteWrites.journalAsync(context.applicationContext, PendingNoteWrites.Entry(displayName, text, attempt = 1))
        queued.merge(displayName, 1, Int::plus)
        send(context, Item.Note(displayName, text, copyKeys, attempt = 1))
    }

    /** Names whose last note save failed and is waiting for a retry: the note field keeps the text and says so. */
    val failedNotes: StateFlow<Set<String>> get() = _failedNotes
    private val _failedNotes = MutableStateFlow<Set<String>>(emptySet())

    /** How many note saves per name are still in the channel; a retry never re-sends a name that is queued. */
    private val queued = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** Runs [block], one short Room write about [displayName] (or about no single recording), in the FIFO. */
    fun write(context: Context, kind: Kind, displayName: String?, copyKeys: Set<String> = emptySet(), block: suspend () -> Unit) =
        send(context, Item.Write(kind, displayName, copyKeys, block))

    /** What [writeTagMany] did, with the names skipped because they were deleted meanwhile (#690 D3). */
    data class ManyResult(val result: TagRepository.AddResult, val dropped: Int)

    /**
     * Adds the tag [input] to every name of [nameToCopyKeys] as ONE FIFO item (#690 D2): each name's presence is checked with ITS
     * own copy keys (D3; GONE is skipped and counted, UNKNOWN is written), then one transaction and one writer request. The
     * name is canonicalised inside the item (D6); [refusedKeys] are Starred's. [onDone] runs on the FIFO's thread after the
     * commit (or the failure), with what happened; it is where the result is told.
     */
    fun writeTagMany(
        context: Context, nameToCopyKeys: Map<String, Set<String>>, input: String, refusedKeys: Set<String>, onDone: (ManyResult) -> Unit,
    ) = write(context, Kind.TAGS, null) {
        val app = context.applicationContext
        val present = nameToCopyKeys.filter { (name, keys) -> presenceOf(app, name, keys) != Presence.GONE }.keys
        val dropped = nameToCopyKeys.size - present.size
        val result = TagRepository.addToMany(app, present, input, refusedKeys)
        val line = when (result) {
            is TagRepository.AddResult.Added ->
                SafeLine.of(CollectionLines.COLLECTION_ADD, Arg.count(result.added), Arg.count(result.already), Arg.count(dropped))
            is TagRepository.AddResult.Failed -> SafeLine.of(CollectionLines.COLLECTION_ADD_FAILED, Arg.cls(result.error))
            TagRepository.AddResult.Refused -> SafeLine.of(CollectionLines.COLLECTION_ADD_REFUSED)
            TagRepository.AddResult.NotATag -> null
        }
        line?.let { CallEndLog.record(app, it) }
        onDone(ManyResult(result, dropped))
    }

    /**
     * Completes when every write enqueued before it is done. Merge awaits it (bounded) before moving notes, so no queued
     * write under an old name lands after the merge moved the note.
     */
    fun barrier(context: Context): CompletableDeferred<Unit> {
        val done = CompletableDeferred<Unit>()
        send(context, Item.Barrier(done))
        return done
    }

    /** Retries every note save that failed earlier (app start, the activity's ON_START). Non-blocking; the read is on IO. */
    fun retryPending(context: Context) = send(context, Item.RetryPending)

    /**
     * The one durable-launch pattern for UI work that must outlive the screen (CH04, CH12; G10's Stop sites use it).
     * Runs on the process scope (IO); a throw is logged with its class name, never a crash.
     */
    fun launchDurable(kind: Kind, block: suspend () -> Unit): Job =
        // Dispatched on the process scope's IO dispatcher, never on the caller's thread (a UI caller stays light).
        ProcessScope.scope.launch(handler) {
            runCatchingSuspend { block() }.onFailure { logFailure(kind, null, it) }
        }

    private fun send(context: Context, item: Item) {
        appContext = context.applicationContext
        ensureConsumer()
        channel.trySend(item)
    }

    @Synchronized
    private fun ensureConsumer() {
        if (consumer != null) return
        consumer = ProcessScope.scope.launch(handler) {
            for (item in channel) {
                val context = appContext ?: continue
                runCatchingSuspend { process(context, item) }.onFailure { logFailure(null, "item", it) }
            }
        }
    }

    private suspend fun process(context: Context, item: Item) {
        when (item) {
            is Item.Barrier -> item.done.complete(Unit)
            is Item.Write -> {
                if (item.name != null && item.kind == Kind.TAGS && presenceOf(context, item.name, item.copyKeys) == Presence.GONE) {
                    CallEndLog.record(context, SafeLine.of(LibraryLines.TAG_WRITE_DROPPED))
                    return
                }
                runCatchingSuspend { item.block() }.onFailure { logFailure(item.kind, null, it) }
            }
            is Item.Note -> try { writeNote(context, item) } finally { queued.computeIfPresent(item.name) { _, n -> if (n <= 1) null else n - 1 } }
            Item.RetryPending -> retryPendingNow(context)
        }
    }

    private suspend fun writeNote(context: Context, item: Item.Note) {
        if (presenceOf(context, item.name, item.copyKeys) == Presence.GONE) {
            PendingNoteWrites.onJournal { PendingNoteWrites.dropIfSame(context, item.name, item.text) }
            _failedNotes.update { it - item.name }
            CallEndLog.record(context, SafeLine.of(LibraryLines.NOTE_WRITE_DROPPED))
            return
        }
        val written = runCatchingSuspend { noteRowWriter(context, item.name, item.text) }
        if (written.isFailure) {
            val failure = written.exceptionOrNull()!!
            // Kept for a retry, unless a newer edit has already replaced it in the journal.
            PendingNoteWrites.onJournal { PendingNoteWrites.replaceIfSame(context, PendingNoteWrites.Entry(item.name, item.text, item.attempt)) }
            _failedNotes.update { it + item.name }
            CallEndLog.record(context, SafeLine.of(LibraryLines.NOTE_WRITE_FAILED_RETRY, Arg.cls(failure)))
            if (item.attempt == 1) toast(context, R.string.note_save_failed_retrying)
            return
        }
        // A success clears the journal entry, but only for this text: a newer edit queued behind it stays on record.
        PendingNoteWrites.onJournal { PendingNoteWrites.dropIfSame(context, item.name, item.text) }
        _failedNotes.update { it - item.name }
        launchDurable(Kind.NOTE) { sidecarRefresher(context, item.name) }
        retryPendingNow(context)
    }

    /** Re-enqueues every pending note behind what is already queued, so a newer edit queued meanwhile still wins. */
    private fun retryPendingNow(context: Context) {
        PendingNoteWrites.all(context).forEach { entry ->
            if (queued.containsKey(entry.name)) return@forEach // its own save is still in the channel
            if (!queuedRetries.add(entry.name)) return@forEach
            channel.trySend(Item.Write(Kind.NOTE, null, emptySet()) {
                queuedRetries.remove(entry.name)
                // Still pending (no newer edit or success dropped it meanwhile): write it again.
                PendingNoteWrites.all(context).firstOrNull { it.name == entry.name }?.let {
                    writeNote(context, Item.Note(it.name, it.text, emptySet(), it.attempt + 1))
                }
            })
        }
    }

    private val queuedRetries = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    /**
     * M5 and R2-M3, in this order: a catalog, transcript, summary or note row READ present is PRESENT (a re-import or a restored file
     * under the same name keeps its note); both READ absent is GONE; a catalog read that failed, with an entry in
     * [RecordingDeleter.completedThisProcess] whose deleted keys include every (non-empty, L5) copy key the write was queued
     * with, is GONE; anything else is UNKNOWN, and a note is written: losing a note is worse than an orphan row.
     */
    internal suspend fun presenceOf(context: Context, name: String, copyKeys: Set<String>): Presence {
        val inCatalog = reads.catalog(context, name)
        val transcript = reads.transcript(context, name)
        val other = reads.otherRows(context, name)
        if (inCatalog == true || transcript == true || other == true) return Presence.PRESENT
        if (inCatalog == false && transcript == false && other == false) return Presence.GONE
        if (inCatalog == null && copyKeys.isNotEmpty()) {
            val deleted = reads.completed(name)
            if (deleted != null && deleted.containsAll(copyKeys)) return Presence.GONE
        }
        return Presence.UNKNOWN
    }

    /** The three readings [presenceOf] uses; null is "could not be read". A seam for tests. */
    internal class Reads(
        val catalog: suspend (Context, String) -> Boolean?,
        val transcript: suspend (Context, String) -> Boolean?,
        val completed: (String) -> Set<String>?,
        /** A summary row or the note row itself (review M3: a summary-only reading view has neither catalog nor transcript). */
        val otherRows: suspend (Context, String) -> Boolean? = { _, _ -> false },
    )

    @androidx.annotation.VisibleForTesting
    internal var reads = Reads(
        catalog = { context, name -> RecordingCatalog.contains(context, name) },
        transcript = { context, name ->
            if (!TranscriptDatabase.exists(context)) false
            else runCatchingSuspend { TranscriptDatabase.get(context).transcriptDao().findTranscript(name) != null }.getOrNull()
        },
        completed = { name -> RecordingDeleter.completedThisProcess(name) },
        otherRows = { context, name ->
            if (!TranscriptDatabase.exists(context)) false
            else runCatchingSuspend {
                val db = TranscriptDatabase.get(context)
                db.summaryDao().summary(name) != null || db.noteDao().note(name) != null
            }.getOrNull()
        },
    )

    /** The Room half of a note save. A seam for tests (a SQLiteFull); always [RecordingExtrasRepository.writeNoteRow]. */
    @androidx.annotation.VisibleForTesting
    internal var noteRowWriter: suspend (Context, String, String) -> Unit = { context, name, text ->
        RecordingExtrasRepository.writeNoteRow(context, name, text)
    }

    /** The sidecar half, outside the FIFO. A seam for tests; always [RecordingExtrasRepository.refreshSidecar]. */
    @androidx.annotation.VisibleForTesting
    internal var sidecarRefresher: suspend (Context, String) -> Unit = { context, name ->
        RecordingExtrasRepository.refreshSidecar(context, name)
    }

    private fun toast(context: Context, text: Int) {
        Handler(Looper.getMainLooper()).post {
            runCatching { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
        }
    }

    /** Shows [text] from any thread. For a durable action's result the user must see (a text file that kept deleted words). */
    fun tell(context: Context, text: Int) = toast(context.applicationContext, text)

    /** [tell] for text already formatted (counts and a collection's name, #690). */
    fun tellText(context: Context, text: String) {
        val app = context.applicationContext
        Handler(Looper.getMainLooper()).post { runCatching { Toast.makeText(app, text, Toast.LENGTH_LONG).show() } }
    }

    /** [kind] null is a failure that belongs to no queued item: [where] says which. */
    private fun logFailure(kind: Kind?, where: String?, e: Throwable) {
        val context = appContext ?: return
        val line: SafeLine = when {
            kind != null -> SafeLine.of(LibraryLines.USER_WRITE_FAILED_KIND, Arg.code(kind), Arg.cls(e))
            where == "item" -> SafeLine.of(LibraryLines.USER_WRITE_FAILED_ITEM, Arg.cls(e))
            else -> SafeLine.of(LibraryLines.USER_WRITE_FAILED_LAUNCH, Arg.cls(e))
        }
        CallEndLog.record(context, line)
    }
}
