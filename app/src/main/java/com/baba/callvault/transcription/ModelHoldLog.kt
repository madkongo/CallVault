/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import com.baba.callvault.utils.AppLogger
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

    private var live: LinkedHashMap<String, String>? = null
    private var lines = 0

    /** Every live record: key to its JSON text. Read once per process, then kept in step with the writes. */
    @Synchronized
    fun readAll(context: Context): Map<String, String> = load(context).toMap()

    @Synchronized
    fun contains(context: Context, key: String): Boolean = load(context).containsKey(key)

    /** Appends the record for [key] (its JSON in [json]); true only when the line is on disk. A failure changes nothing here. */
    @Synchronized
    fun put(context: Context, key: String, json: JSONObject): Boolean {
        val map = load(context)
        val text = JSONObject(json.toString()).put(KEY, key).toString()
        if (!append(context, text)) return false
        map[key] = text
        lines++
        compactIfDue(context)
        return true
    }

    /** Appends a tombstone for each of [keys] that is live; true when none was live or all are on disk. A failure leaves that record live. */
    @Synchronized
    fun remove(context: Context, keys: Collection<String>): Boolean {
        val map = load(context)
        var all = true
        for (key in keys.filter { it in map }) {
            if (append(context, JSONObject().put(DELETE, key).toString())) {
                map.remove(key)
                lines++
            } else {
                all = false
            }
        }
        compactIfDue(context)
        return all
    }

    private fun load(context: Context): LinkedHashMap<String, String> {
        live?.let { return it }
        val map = LinkedHashMap<String, String>()
        var count = 0
        val file = fileFor(context)
        if (file.isFile) {
            runCatching {
                file.bufferedReader().useLines { all ->
                    all.filter { it.isNotBlank() }.forEach { line ->
                        count++
                        val obj = runCatching { JSONObject(line) }.getOrNull()
                        when {
                            obj == null -> AppLogger.w(TAG, "Skipped an unreadable line of the model hold log")
                            obj.has(DELETE) -> map.remove(obj.optString(DELETE))
                            obj.has(KEY) -> map[obj.getString(KEY)] = line
                        }
                    }
                }
            }.onFailure { AppLogger.w(TAG, "The model hold log could not be read in full: ${it.javaClass.simpleName}") }
        }
        lines = count
        live = map
        return map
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
        if (lines <= COMPACT_MIN_LINES || lines <= 2 * map.size) return
        val file = fileFor(context)
        val temp = File(file.parentFile, file.name + ".tmp")
        runCatching {
            FileOutputStream(temp).use { out ->
                map.values.forEach { out.write(("\n" + it).toByteArray(Charsets.UTF_8)) }
                out.fd.sync()
            }
            check(temp.renameTo(file)) { "rename failed" }
            lines = map.size
        }.onFailure {
            // The log is still whole and correct, only longer: tried again at the next write (which writes the temporary file anew).
            AppLogger.w(TAG, "The model hold log could not be compacted: ${it.javaClass.simpleName}")
        }
    }

    @androidx.annotation.VisibleForTesting
    @Synchronized
    internal fun resetForTest(context: Context? = null) {
        live = null
        lines = 0
        fileFor = { c -> File(c.applicationContext.filesDir, FILE) }
        // Emptied, not deleted: the file belongs to the test's own sandbox.
        context?.let { runCatching { FileOutputStream(fileFor(it)).close() } }
    }

    /** Test seam: how many lines the file holds, and how many records are live. */
    @androidx.annotation.VisibleForTesting
    @Synchronized
    internal fun sizeForTest(context: Context): Pair<Int, Int> = load(context).let { lines to it.size }
}
