/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.content.Context
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import com.baba.callvault.utils.safelog.SafeLine
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.baba.callvault.system.diagnostics.AlwaysOnRedactor

/**
 * The setup, written down whether or not anyone asked for a log: the first run, and again every time the setup
 * screens show while no recorder is connected (see [reopenForNewSetup]).
 *
 * **Why it exists.** The debug log is off by default, and a phone that cannot record from the very
 * first launch is exactly the phone whose owner has not been told to switch anything on. By the time
 * we ask, the moment is gone — and one reporter had already uninstalled. This file is small, narrow
 * and always there, so that first attempt can be read afterwards.
 *
 * **What it holds.** Only the lines [SetupJournalPolicy] allows: finding the ADB service, connecting
 * to it, launching the daemon, the grants and the modes. Nothing about a call, its audio or its text.
 * The lines are already redacted by [AppLogger] before they arrive here.
 *
 * **How it ends.** It stops at [SetupJournalPolicy.MAX_BYTES] and it stops for good the first time a
 * recorder connects — the two ways of saying "there is nothing more to learn here". It never rotates:
 * the first run is the valuable part, and rotation is the one behaviour that would discard it.
 *
 * Every method swallows its own failures. A diagnostic that can break the app it diagnoses is worse
 * than no diagnostic.
 */
object SetupJournal {

    private const val TAG = "CV:SetupJournal"
    private const val STAMP_FORMAT = "yyyy-MM-dd HH:mm:ss.SSS"

    @Volatile private var file: File? = null
    @Volatile private var bytesWritten = 0L
    @Volatile private var closed = false
    private val gate = RepeatGate()

    /** One lock for every change of the file and of the state describing it (review): record, seal, reopen, clear, init. */
    private val lock = Any()

    /** Opens (or reopens) the journal for this process. Called once, from [AppLogger.init]. */
    fun init(context: Context) = synchronized(lock) {
        runCatching {
            val f = File(context.filesDir, "setup-journal.log")
            file = f
            bytesWritten = if (f.exists()) f.length() else 0L
            // A journal that already ended stays ended across restarts, until a setup screen reopens it.
            // Judged by the LAST of the two markers, not by the last line: a mode change is written after
            // the end marker (see SetupJournalPolicy), so the end marker is no longer always the last line.
            closed = bytesWritten > 0 && isSealed(f.readText())
            if (bytesWritten == 0L) append("=== CallVault setup journal — first run, always on ===")
        }.onFailure { android.util.Log.w(TAG, "Could not open the setup journal: ${it.message}") }
    }

    /**
     * Records one already-redacted line, if the policy allows it. The AppLogger feed: it hands over rendered text, so this
     * String form stays marked until SJ2 removes the feed (design W3-G12B2 §4.2).
     *
     * Called from [AppLogger] on every log line in the app, so the refusal path does no work beyond a
     * set lookup and two volatile reads.
     */
    @LegacyAlwaysOnLine
    fun record(tag: String, line: String) = store(tag, line)

    /**
     * Writes one setup line: today's `time [level] tag: message` (the repeat gate's `drop(24)` relies on that shape), with the
     * message rendered from a typed line. Only [SetupLog] calls it. Kept, thinned and capped exactly as [record] does.
     */
    fun write(tag: SetupTag, level: Char, line: SafeLine) {
        if (!SetupJournalPolicy.shouldRecord(tag.tag, closed, bytesWritten)) return
        store(tag.tag, "${SimpleDateFormat(STAMP_FORMAT, Locale.US).format(Date())} [$level] ${tag.tag}: ${line.render()}")
    }

    private fun store(tag: String, line: String) {
        if (!SetupJournalPolicy.shouldRecord(tag, closed, bytesWritten)) return
        val clean = AlwaysOnRedactor.clean(SetupJournalPolicy.scrub(line))
        synchronized(lock) {
            // Asked again under the lock: a seal or a reopen may have happened since the cheap look above.
            if (!SetupJournalPolicy.shouldRecord(tag, closed, bytesWritten)) return
            // Everything after "yyyy-MM-dd HH:mm:ss.SSS " is the message, which is what repeats.
            val skipped = gate.admit(tag, clean.drop(24), System.currentTimeMillis())
            if (skipped < 0) return
            if (skipped > 0) append("(… $skipped identical $tag lines since the one before were left out)")
            append(clean)
            if (bytesWritten >= SetupJournalPolicy.MAX_BYTES) {
                append("=== journal full; setup was still not finished at this point $END_MARKER ===")
                closed = true
            }
        }
    }

    /**
     * Ends the journal because a recorder connected — setup worked, and the file has served.
     *
     * Idempotent, and safe to call from any thread: the recorder can connect more than once, and only
     * the first time is worth a line.
     */
    fun markSetupSucceeded() {
        synchronized(lock) {
            if (closed) return
            closed = true
            append("=== a recorder connected; setup finished $END_MARKER ===")
        }
    }

    /**
     * Opens a journal that already ended, because the setup screens are showing again.
     *
     * **Why.** The journal seals itself the first time any recorder connects. A Pixel 7 reporter (BabApps item 92,
     * 2026-11-15) had connected one through Shizuku weeks earlier, so the journal was sealed; he then moved to
     * standalone mode, lost the pairing and was stuck at "Let's get set up" with a journal that recorded nothing
     * of it. A setup screen being on show IS the evidence that setup is not finished, so it re-arms the journal.
     *
     * Keeps only the newest [REOPEN_KEEP_BYTES] of what was there (so the byte cap leaves room for this attempt;
     * an older success record falls out of the journal and survives only in a report sent earlier)
     * and a marker line says where the new attempt starts. Does nothing while the journal is open, so showing
     * the screens again never trims a live attempt. Ended again by [markSetupSucceeded].
     */
    /** Whether a setup screen showing should reopen a sealed journal: only while no recorder is connected. */
    fun mayReopen(recorderConnected: Boolean): Boolean = !recorderConnected

    @LegacyAlwaysOnLine
    fun reopenForNewSetup(reason: String) = reopen(reason)

    /** [reopenForNewSetup] with a typed reason: the setup screens' own wording, never caller text. */
    fun reopenForNewSetup(reason: SafeLine) = reopen(reason.render())

    private fun reopen(reason: String) = synchronized(lock) {
        if (!closed) return@synchronized
        runCatching {
            val f = file ?: return@runCatching
            if (f.exists()) {
                val text = f.readText()
                val trimmed = trimForReopen(text, REOPEN_KEEP_BYTES)
                if (trimmed != text) writeAtomically(f, trimmed)
            }
            bytesWritten = if (f.exists()) f.length() else 0L
            closed = false
            append("=== setup needed again ($reason); $REOPEN_MARKER ===")
        }.onFailure { android.util.Log.w(TAG, "Could not reopen the setup journal: ${it.message}") }
    }

    /** Replaces [f] with [text] through a temporary file and a rename, so a kill mid-write cannot leave half a journal. */
    private fun writeAtomically(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            runCatching { tmp.delete() }
            throw java.io.IOException("could not replace ${f.name}")
        }
    }

    /** Tests only: the journal points at no file, so a line from an earlier test's leftover thread lands nowhere (SharedStateReset). */
    internal fun forgetForTest() = synchronized(lock) {
        file = null
        bytesWritten = 0L
        closed = false
    }

    /** The journal's size on disk, for the Debug screen. Zero when there is none. */
    fun sizeBytes(): Long = synchronized(lock) { runCatching { file?.takeIf { it.exists() }?.length() ?: 0L }.getOrDefault(0L) }

    /** The journal's contents for a debug report, or null when there is nothing to show. */
    fun readForReport(): String? = synchronized(lock) {
        // Under the same lock as record, seal and reopen: a report can never end on a half-written line.
        runCatching { file?.takeIf { it.exists() && it.length() > 0 }?.readText() }.getOrNull()
    }

    /**
     * Deletes it, for a user who deletes their logs. "Gone" has to mean gone here too — and then it
     * starts again, because the alternative is a journal that is silently dead until the next cold
     * start.
     *
     * That is not hypothetical: deleting the logs mid-session left nothing to collect into, the setup
     * path says nothing at all on a phone that is already recording, and the next bug report went out
     * with no journal in it. Re-seeding the header here means the file exists from this moment on.
     */
    fun clear() = synchronized(lock) {
        runCatching {
            file?.delete()
            bytesWritten = 0L
            closed = false
            append("=== CallVault setup journal — restarted after the log was deleted ===")
        }.onFailure { android.util.Log.w(TAG, "Could not clear the setup journal: ${it.message}") }
    }

    private fun append(line: String) {
        val f = file ?: return
        runCatching {
            f.appendText(line + "\n")
            bytesWritten = f.length()
        }.onFailure { android.util.Log.w(TAG, "Could not write to the setup journal: ${it.message}") }
    }

    /** Written into the closing line, so a reopened journal can tell it has already finished. */
    private const val END_MARKER = "[journal-end]"

    /** Written into the reopening line; whichever of the two markers comes last says whether the journal is open. */
    private const val REOPEN_MARKER = "journal reopened"

    /** Whether a journal's text ends in the sealed state. Pure, so it can be tested without a file. */
    internal fun isSealed(text: String): Boolean = text.lastIndexOf(END_MARKER) > text.lastIndexOf(REOPEN_MARKER)

    /** How much of an older journal survives [reopenForNewSetup]. */
    const val REOPEN_KEEP_BYTES = 16 * 1024

    /**
     * The newest [keepBytes] of [text], starting on a whole line. The first line (the file's header) is not kept
     * separately: the reopen marker says what happened, and the old header would only be noise in the middle.
     */
    internal fun trimForReopen(text: String, keepBytes: Int): String {
        if (text.length <= keepBytes) return text
        val tail = text.takeLast(keepBytes)
        val firstNewline = tail.indexOf('\n')
        return if (firstNewline < 0) "" else tail.substring(firstNewline + 1)
    }
}
