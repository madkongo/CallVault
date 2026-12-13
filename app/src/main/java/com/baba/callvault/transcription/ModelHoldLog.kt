/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MiscLines
import java.io.File
import java.io.FileOutputStream
import org.json.JSONObject

/**
 * Where the runs held for a missing model are kept (BabApps #576 M4): an append-only log of one line per hold or release, instead of one
 * preferences key per held call.
 *
 * Why not the preferences file: a phone with no model holds EVERY call (none is dropped, the notice promises it), and a preferences file
 * is rewritten whole on each commit, so the cost of holding one more call grew with all the calls already held. Here a hold is one
 * appended line, written and synced before it is reported ([put] returns false when it could not be), and a release is one appended
 * tombstone. The log is compacted (written whole to a temporary file, synced, renamed over) only when it holds more than twice its live
 * lines, so the amortised cost of a hold or a release stays one line.
 *
 * What stays the same: the record is the same JSON as in the preferences file, [TranscriptionParking] is still the only reader and
 * writer, and a record in the old place (written by the build before this one) is still read, released and removed there: nothing
 * migrates at once, nothing is lost. Not chosen, and why: "held since T plus a rule that finds the calls since T" would have to recompute
 * what each hold carries (a tap's language and engine, the delete-stamp sequence the request had, the Drive-only flag) and would change
 * what the Drive-move guard and the rename and delete paths read; a table in the database needs a schema bump and a rollback floor for
 * what is a short queue.
 *
 * A torn last line (a crash in the middle of an append) is skipped when read: its hold was never reported, so its run was kept by the
 * caller. Each record is written with a newline BEFORE it, so a torn line never joins the next one.
 */
internal object ModelHoldLog {

    private const val TAG = "CV:ModelHoldLog"
    private const val FILE = "cv_model_holds.jsonl"
    private const val KEY = "key"
    private const val DELETE = "del"

    /** The log is rewritten only when it is longer than this many lines AND holds more than twice its live records. */
    private const val COMPACT_MIN_LINES = 64

    /** Test seam: the log's file (a test points it at somewhere that cannot be written, as a full disk is). */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var fileFor: (Context) -> File = { context -> File(context.applicationContext.filesDir, FILE) }

    /** Test seam: how the log is read (a test makes the read fail part-way, as a failing disk does). */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var readerFor: (File) -> java.io.Reader = { file -> file.reader(Charsets.UTF_8) }

    /** The whole log, once read in full (a partial read is never kept here). */
    private var live: LinkedHashMap<String, String>? = null
    private var lines = 0

    /** The kinds of partial-read failure already told in the always-on log in this process. */
    private val partialTold = HashSet<String>()

    /** After a failed compaction: the line count at which it is tried again (so a full disk does not make every write retry and tell it). */
    private var compactRetryAtLines = 0

    /** What one read of the file found. [degraded]: the read stopped part-way, so [map] is only the start of the log. */
    private class Snapshot(val map: LinkedHashMap<String, String>, val degraded: Boolean)

    /** Every live record: key to its JSON text. Read once per process when it was read in full, then kept in step with the writes. */
    @Synchronized
    fun readAll(context: Context): Map<String, String> = load(context).map.toMap()

    @Synchronized
    fun contains(context: Context, key: String): Boolean = load(context).map.containsKey(key)

    /** Every live record when the log was read in full; null after a partial read (BabApps #576 L3: no seed from part of the log). */
    @Synchronized
    fun readWhole(context: Context): Map<String, String>? = load(context).takeUnless { it.degraded }?.map?.toMap()

    /**
     * Appends the record for [key] (its JSON in [json]); true only when the line is on disk. A failure changes nothing here. After a
     * partial read nothing is appended and false is returned (round 5, A3): the caller keeps its run (the MODEL_MISSING retry) instead of
     * a hold in a log that cannot be read whole, and no line is left behind for a run that is also retried.
     */
    @Synchronized
    fun put(context: Context, key: String, json: JSONObject): Boolean {
        val snapshot = load(context)
        if (snapshot.degraded) return false
        val text = JSONObject(json.toString()).put(KEY, key).toString()
        if (!append(context, text)) return false
        snapshot.map[key] = text
        lines++
        compactIfDue(context)
        return true
    }

    /**
     * Appends a tombstone for each of [keys] that is live; true when none was live or all are on disk. A failure leaves that record live.
     * After a partial read a key that was not read may still be live, so a tombstone is appended for every key asked for (a tombstone of a
     * key that is not there removes nothing).
     */
    @Synchronized
    fun remove(context: Context, keys: Collection<String>): Boolean {
        val snapshot = load(context)
        var all = true
        for (key in keys.filter { snapshot.degraded || it in snapshot.map }) {
            if (append(context, JSONObject().put(DELETE, key).toString())) {
                if (!snapshot.degraded) {
                    snapshot.map.remove(key)
                    lines++
                }
            } else {
                all = false
            }
        }
        if (!snapshot.degraded) compactIfDue(context)
        return all
    }

    private fun load(context: Context): Snapshot {
        live?.let { return Snapshot(it, degraded = false) }
        val map = LinkedHashMap<String, String>()
        var count = 0
        var unreadable = 0
        var readFailure: Throwable? = null
        val file = fileFor(context)
        if (file.isFile) {
            try {
                java.io.BufferedReader(readerFor(file)).useLines { all ->
                    all.filter { it.isNotBlank() }.forEach { line ->
                        count++
                        val obj = runCatching { JSONObject(line) }.getOrNull()
                        when {
                            obj == null -> unreadable++
                            obj.has(DELETE) -> map.remove(obj.optString(DELETE))
                            obj.has(KEY) -> map[obj.getString(KEY)] = line
                        }
                    }
                }
            } catch (e: java.io.IOException) {
                readFailure = e
            } catch (e: RuntimeException) {
                readFailure = e
            }
        }
        if (readFailure != null) {
            // Only the start of the log was read: not kept (the next use reads it again), never compacted from, never added to. Told in the
            // always-on log once per process for each kind of failure, with how far the read got (round 5, defect 2): a disk that keeps
            // failing would otherwise add a line at every hold and release. Its unreadable lines are told by the first whole read.
            AppLogger.w(TAG, "The model hold log could not be read in full after $count line(s): ${readFailure.javaClass.simpleName}")
            if (partialTold.add(readFailure.javaClass.name)) {
                CallEndLog.record(context, SafeLine.of(MiscLines.MODEL_HOLD_LOG_READ_PARTIAL, Arg.failure(readFailure), Arg.count(count)))
            }
            return Snapshot(map, degraded = true)
        }
        if (unreadable > 0) CallEndLog.record(context, SafeLine.of(MiscLines.MODEL_HOLD_LOG_LINES_UNREADABLE, Arg.count(unreadable)))
        lines = count
        compactRetryAtLines = 0
        live = map
        return Snapshot(map, degraded = false)
    }

    /** One synced append. The leading newline keeps a torn earlier line from joining this one. */
    private fun append(context: Context, text: String): Boolean = runCatching {
        val file = fileFor(context)
        file.parentFile?.mkdirs()
        FileOutputStream(file, true).use { out ->
            out.write(("\n" + text).toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
    }.onFailure { AppLogger.w(TAG, "A model hold line could not be written: ${it.javaClass.simpleName}") }.isSuccess

    private fun compactIfDue(context: Context) {
        val map = live ?: return
        if (lines <= COMPACT_MIN_LINES || lines <= 2 * map.size || lines < compactRetryAtLines) return
        val file = fileFor(context)
        val temp = File(file.parentFile, file.name + ".tmp")
        runCatching {
            FileOutputStream(temp).use { out ->
                map.values.forEach { out.write(("\n" + it).toByteArray(Charsets.UTF_8)) }
                out.fd.sync()
            }
            check(temp.renameTo(file)) { "rename failed" }
            lines = map.size
            compactRetryAtLines = 0
        }.onFailure {
            // The log is still whole and correct, only longer: tried again after another stretch of writes (a full disk fails the same way
            // at every write), and told in the always-on log.
            compactRetryAtLines = lines + COMPACT_MIN_LINES
            AppLogger.w(TAG, "The model hold log could not be compacted: ${it.javaClass.simpleName}")
            CallEndLog.record(context, SafeLine.of(MiscLines.MODEL_HOLD_LOG_NOT_COMPACTED, Arg.failure(it)))
        }
    }

    @androidx.annotation.VisibleForTesting
    @Synchronized
    internal fun resetForTest(context: Context? = null) {
        live = null
        lines = 0
        compactRetryAtLines = 0
        partialTold.clear()
        fileFor = { c -> File(c.applicationContext.filesDir, FILE) }
        readerFor = { file -> file.reader(Charsets.UTF_8) }
        // Emptied, not deleted: the file belongs to the test's own sandbox.
        context?.let { runCatching { FileOutputStream(fileFor(it)).close() } }
    }

    /** Test seam: how many lines the file holds, and how many records are live. */
    @androidx.annotation.VisibleForTesting
    @Synchronized
    internal fun sizeForTest(context: Context): Pair<Int, Int> = load(context).let { lines to it.map.size }
}
