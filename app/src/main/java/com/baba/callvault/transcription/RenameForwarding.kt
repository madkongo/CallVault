/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.DurablePrefs
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines

/**
 * A renamed recording keeps its queued work (G10 §3.2, N2-104, L6).
 *
 * Queued work names its recording by display name (its input and its name tag), and a rename outside the app changes
 * that name after the work was queued. The rescan writes `old -> new` here when it re-links a rename, and every reader of
 * a queued name resolves it first, so the run, its claim, its store and both Stops reach the recording under its new name.
 *
 * Device-local (appendix B: kept out of settings export). Value = new name + `|` + wall-clock ms; the time is an age
 * bound for pruning only, never an identity.
 */
@DurablePrefs(offMain = "DeviceFolderRescan.applyRename and the app-start release thread run off the main thread")
internal object RenameForwarding {

    const val FILE = "cv_rename_forwarding"

    /** A chain longer than this is treated as corrupt (§3.2). */
    const val MAX_HOPS = 8

    /** Entries older than this are pruned at app start (§12 Q10). */
    const val MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000

    private const val SEPARATOR = '|'

    sealed interface Resolved {
        /** The recording is there under [name]; [hops] renames were followed to reach it. */
        data class Name(val name: String, val hops: Int) : Resolved
        /** The chain ends at a name that is not in the catalog: the recording is gone. */
        data object Gone : Resolved
        /** A cycle, too many hops or a corrupt entry: also "gone", with a line. */
        data class Unusable(val reason: String) : Resolved
        /** The catalog could not be read: the run waits (retry), its work is not consumed. */
        data object Unread : Resolved
    }

    /** Test seam for "is this name in the catalog"; null = unreadable. The debug hook `tx_catalog_unread` forces null. */
    internal val defaultCatalogContains: suspend (Context, String) -> Boolean? = { c, n ->
        if (com.baba.callvault.server.DebugFaults.current().has(com.baba.callvault.server.DebugFaults.Fault.TX_CATALOG_UNREAD)) null
        else RecordingCatalog.contains(c, n)
    }

    internal var catalogContains: suspend (Context, String) -> Boolean? = defaultCatalogContains

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Records that [from] is now [to]. Committed: a forwarding a process death forgets strands the queued work. */
    fun commit(context: Context, from: String, to: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (from == to) return true
        // [to] is a recording's name again: a stale entry under it would send that recording's Stop or Delete to whatever it
        // used to forward to, or another recording's to it (r2 L1). A catalog name is never forwarded.
        return prefs(context).edit().remove(to).putString(from, "$to$SEPARATOR$nowMs").commit()
    }

    /** The name [from] was renamed to, or null when there is no entry or it is unreadable. */
    private fun next(entries: Map<String, *>, from: String): String? =
        (entries[from] as? String)?.substringBeforeLast(SEPARATOR, missingDelimiterValue = "")?.takeIf { it.isNotEmpty() }

    /**
     * Where [name] is now (§3.2 table). A name present in the catalog is never forwarded, so a reused name keeps its own
     * work; otherwise up to [MAX_HOPS] renames are followed and the first catalog-present name wins.
     */
    suspend fun resolve(context: Context, name: String): Resolved {
        when (catalogContains(context, name)) {
            true -> return Resolved.Name(name, 0)
            null -> return Resolved.Unread
            false -> Unit
        }
        val entries = runCatchingSuspend { prefs(context).all }.getOrNull() ?: return unusable(context, "unreadable", SafeLine.of(LibraryLines.RENAME_UNUSABLE_UNREADABLE))
        val seen = mutableSetOf(name)
        var current = name
        for (hop in 1..MAX_HOPS) {
            val raw = entries[current] ?: return Resolved.Gone
            current = next(entries, current) ?: return if (raw is String) unusable(context, "corrupt", SafeLine.of(LibraryLines.RENAME_UNUSABLE_CORRUPT)) else unusable(context, "corrupt type", SafeLine.of(LibraryLines.RENAME_UNUSABLE_CORRUPT_TYPE))
            if (!seen.add(current)) return unusable(context, "cycle", SafeLine.of(LibraryLines.RENAME_UNUSABLE_CYCLE))
            when (catalogContains(context, current)) {
                true -> {
                    CallEndLog.record(context, SafeLine.of(LibraryLines.RENAME_FOLLOWED, Arg.count(hop)))
                    return Resolved.Name(current, hop)
                }
                null -> return Resolved.Unread
                false -> Unit
            }
        }
        return unusable(context, "more than $MAX_HOPS hops", SafeLine.of(LibraryLines.RENAME_UNUSABLE_HOPS, Arg.count(MAX_HOPS)))
    }

    /**
     * The name a run uses for [queued] (§3.2 callers): where it is now; the queued name itself when the recording is gone
     * (the run then finds no recording and skips, as it always did); null when the catalog could not be read, so the run
     * waits and asks again.
     */
    suspend fun nameForRun(context: Context, queued: String): String? = when (val r = resolve(context, queued)) {
        is Resolved.Name -> r.name
        Resolved.Unread -> null
        Resolved.Gone, is Resolved.Unusable -> queued
    }

    private fun unusable(context: Context, reason: String, line: SafeLine): Resolved {
        CallEndLog.record(context, line)
        return Resolved.Unusable(reason)
    }

    /**
     * [names] plus every name whose chain of renames leads to one of them, without reading the catalog (§3.1 `resolvedNames`):
     * work queued under an old name of a recording belongs to that recording.
     */
    fun withNamesForwardingTo(context: Context, names: Collection<String>): Set<String> {
        val entries = runCatching { prefs(context).all }.getOrNull().orEmpty()
        if (entries.isEmpty()) return names.toSet()
        val targets = names.toSet()
        val result = targets.toMutableSet()
        for (key in entries.keys) {
            var current = key
            val seen = mutableSetOf(key)
            for (hop in 1..MAX_HOPS) {
                current = next(entries, current) ?: break
                if (!seen.add(current)) break
                if (current in targets) { result += key; break }
            }
        }
        return result
    }

    /**
     * [names] plus every name each of them was renamed to, following the chain without reading the catalog (G10-F, the Drive
     * move's pending names): work queued under an old name decodes the recording under its new one. Null when the forwarding
     * file cannot be read (unknown, never "no renames"). A cycle or a chain past [MAX_HOPS] stops there; the names reached count.
     */
    fun withForwardedNames(context: Context, names: Collection<String>): Set<String>? {
        val entries = runCatching { prefs(context).all }.getOrNull() ?: return null
        val result = names.toMutableSet()
        if (entries.isEmpty()) return result
        for (name in names) {
            var current = name
            for (hop in 1..MAX_HOPS) {
                current = next(entries, current) ?: break
                if (!result.add(current) && current == name) break
            }
        }
        return result
    }

    /**
     * App-start pruning (§3.2): entries older than [MAX_AGE_MS], and entries whose old name is back in the catalog (a reused
     * name is its own recording again). A catalog that cannot be read keeps the entry. Returns how many were removed.
     */
    suspend fun prune(context: Context, nowMs: Long = System.currentTimeMillis()): Int {
        val entries = runCatchingSuspend { prefs(context).all }.getOrNull() ?: return 0
        val drop = entries.filter { (key, raw) ->
            val at = (raw as? String)?.substringAfterLast(SEPARATOR, "")?.toLongOrNull()
            at == null || nowMs - at > MAX_AGE_MS || catalogContains(context, key) == true
        }.keys
        if (drop.isEmpty()) return 0
        val edit = prefs(context).edit()
        drop.forEach(edit::remove)
        return if (edit.commit()) drop.size else 0
    }
}
