/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.UserWrites
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.FavouriteRepository
import com.baba.callvault.data.transcripts.TagRepository
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.trash.TrashedKeys
import com.baba.callvault.data.userdata.UserDataStore
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.UnstarRisk.Kind
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CollectionLines
import com.baba.callvault.utils.safelog.templates.RescueLines
import kotlinx.coroutines.CancellationException

/**
 * The batch half of [UnstarGuard] (#690 D20): removing a tag (a call leaves a collection, a collection is deleted, a chip is
 * removed) can take a call's LAST mark away, and a call with no star and no tag is no longer kept from the clean-up. So, before
 * anything changes, this works out which calls lose their last mark, judges them ONCE with [UnstarRisk.judgeMany], and asks
 * when the next clean-up could delete one. All or nothing: "Keep them" changes nothing.
 *
 * Every subject is held in [UnstarGuard]'s in-flight set from the check until its FIFO item has committed (or the user kept
 * them), so a second removal on a held call is refused (BUSY) instead of being judged against marks about to change (T21).
 */
object MarkRemoval {

    /** Which act asks. Every one removes [Ask.tag] from [Ask.subjects]; a delete removes it from every call carrying it. */
    enum class Act { REMOVE_TAG, REMOVE_FROM_COLLECTION, DELETE_COLLECTION }

    /** What the dialog needs. [count] calls could be deleted (asked or unknown); [unknownOnly]: none was known to be at risk. */
    data class Ask(
        val act: Act,
        val tag: String,
        val subjects: Set<String>,
        val count: Int,
        val unknownOnly: Boolean,
        val nextSweepAtMillis: Long,
        /** The clean-up time, for working the next run out again when [nextSweepAtMillis] is stale ([UnstarWhen]). */
        val hour: Int,
        val minute: Int,
        /** The calls the removal writes to; [subjects] minus the trashed ones for a delete (round 2 F1), else [subjects]. */
        val targets: Set<String> = subjects,
    )

    sealed interface Outcome {
        /** A subject is held by another change still being saved: nothing changed. */
        data object Busy : Outcome
        /** Nothing is at risk: the removal was handed to the FIFO. */
        data object Started : Outcome
        /** The user must answer first; nothing changed yet and the subjects stay held. */
        data class Asking(val ask: Ask) : Outcome
    }

    /** Everything [Core] reads or writes. */
    interface Env {
        suspend fun rules(): UnstarRisk.Rules
        suspend fun catalogue(): List<RecordingEntry>?
        /**
         * The superseded 2.5.1 originals ([com.baba.callvault.data.recordings.SupersededOriginals]), or null when they cannot be read.
         * The clean-up never deletes one by age or by the cap, and leaves them out of its cap total, so the guard judges as it does.
         */
        suspend fun superseded(): Set<String>? = emptySet()
        suspend fun stars(): Set<String>
        /** Every name with its tags, read once. */
        suspend fun assignments(): Map<String, Set<String>>
        /** The trashed names, or null when the trash cannot be read (then trashed calls are judged: it only over-asks). */
        suspend fun trashedNames(): Set<String>?
        /** Every name the clean-up spares as marked (stars, tags, what the sidecar cache keeps), for the cap. */
        suspend fun marked(): Set<String>
        fun now(): Long
        fun cleanupHour(): Int
        fun cleanupMinute(): Int
        /** Runs the removal in the user-write FIFO; [done] MUST be called once it committed or failed, on every path. */
        fun enqueue(act: Act, tag: String, subjects: Set<String>, done: () -> Unit)
        /** Always-on event line: counts and codes only. */
        fun record(line: SafeLine)
        fun debug(message: String)
    }

    class Core(private val env: Env, private val inFlight: MutableSet<String>) {

        /** Checks and, when nothing is at risk, starts the removal of [tag] from [subjects] ([Act.DELETE_COLLECTION]: every carrier). */
        suspend fun begin(act: Act, tag: String, subjects: Set<String>): Outcome {
            val names = if (act == Act.DELETE_COLLECTION) carriersOf(tag) else subjects
            if (!hold(names)) {
                env.record(SafeLine.of(RescueLines.MARKS_BUSY))
                return Outcome.Busy
            }
            var targets = names
            val ask = try {
                targets = targetsOf(act, names)
                judge(act, tag, names)?.copy(targets = targets)
            } catch (e: CancellationException) {
                release(names)
                throw e
            } catch (e: Exception) {
                env.record(SafeLine.of(RescueLines.UNSTAR_CHECK_UNKNOWN, Arg.cls(e)))
                env.debug("Mark removal check failed: ${e.message}")
                Ask(act, tag, names, names.size.coerceAtLeast(1), unknownOnly = true, nextSweep(), env.cleanupHour(), env.cleanupMinute(), targets)
            }
            if (ask == null) {
                start(act, tag, names, targets)
                return Outcome.Started
            }
            env.record(SafeLine.of(RescueLines.MARKS_ASKED, Arg.count(ask.count)))
            return Outcome.Asking(ask)
        }

        /** The user chose "Remove anyway". */
        fun confirm(ask: Ask) {
            env.record(SafeLine.of(RescueLines.MARKS_REMOVED_ANYWAY, Arg.count(ask.count)))
            start(ask.act, ask.tag, ask.subjects, ask.targets)
        }

        /** The user chose "Keep them", or dismissed the dialog: nothing changes. */
        fun keep(ask: Ask) {
            release(ask.subjects)
            env.record(SafeLine.of(RescueLines.MARKS_KEPT, Arg.count(ask.count)))
        }

        /** Holds [names] until the FIFO item that writes [targets] is done. */
        private fun start(act: Act, tag: String, names: Set<String>, targets: Set<String>) {
            try {
                env.enqueue(act, tag, targets) { release(names) }
            } catch (e: Exception) {
                release(names)
                throw e
            }
        }

        private suspend fun carriersOf(tag: String): Set<String> = env.assignments().filterValues { tag in it }.keys

        /**
         * A delete writes only to the carriers it held, less the trashed ones (round 2 F1): a trashed call was not judged, so it
         * keeps its tag (and its protection) for when it is restored, and a call that gained the tag after the check keeps it too.
         * An unreadable trash judged the trashed calls as well, so then every held carrier is written.
         */
        private suspend fun targetsOf(act: Act, names: Set<String>): Set<String> {
            if (act != Act.DELETE_COLLECTION) return names
            val trashed = env.trashedNames() ?: return names
            return names - trashed
        }

        /** Holds every one of [names], or none: a name already held refuses the whole act. */
        private fun hold(names: Set<String>): Boolean {
            val taken = ArrayList<String>(names.size)
            for (n in names) {
                if (!inFlight.add(n)) {
                    taken.forEach(inFlight::remove)
                    return false
                }
                taken += n
            }
            return true
        }

        private fun release(names: Set<String>) = names.forEach(inFlight::remove)

        private fun nextSweep() = RetentionScheduler.nextRunMillis(env.now(), env.cleanupHour(), env.cleanupMinute())

        /** Null when no subject loses its last mark at risk; otherwise the counted ask. Marks are read AFTER the hold. */
        private suspend fun judge(act: Act, tag: String, names: Set<String>): Ask? {
            val rules = env.rules()
            if (rules.isOff) return null
            val losing = losingOf(tag, names)
            if (losing.isEmpty()) return null
            // As the sweep reads it: without the superseded originals. Unreadable, they stay in and are judged (it only over-asks).
            val superseded = env.superseded()
            val catalogue = env.catalogue()?.let { all -> if (superseded.isNullOrEmpty()) all else all.filterNot { it.displayName in superseded } }
            if (catalogue == null) env.record(SafeLine.of(RescueLines.UNSTAR_CATALOG_UNREADABLE))
            val byName = catalogue?.associateBy { it.displayName }
            val unknown = HashSet<String>()
            val members = ArrayList<UnstarRisk.Member>()
            for (n in losing) {
                // A parked record's tag may protect a renamed file by size (rule d): never judged SAFE by its name.
                if (n.startsWith(UserDataStore.PARKED_PREFIX)) { unknown += n; continue }
                // An import is never deleted by the clean-up, nor is a superseded original (only the user's own delete takes it).
                if (!RetentionPolicy.agesOut(n)) continue
                if (superseded != null && n in superseded) continue
                val row = byName?.get(n)
                if (catalogue != null && row == null) { unknown += n; continue }
                members += UnstarRisk.Member(n, null, listOfNotNull(row?.lastModified))
            }
            val sweepAt = nextSweep()
            val marked = if (rules.capBytes > 0L) env.marked() else emptySet()
            val verdicts = UnstarRisk.judgeMany(members, catalogue, marked, rules, sweepAt, env.now())
            val asked = verdicts.count { it.value.kind == Kind.ASK }
            unknown += verdicts.filterValues { it.kind == Kind.UNKNOWN }.keys
            if (asked + unknown.size == 0) return null
            return Ask(act, tag, names, asked + unknown.size, unknownOnly = asked == 0, sweepAt, env.cleanupHour(), env.cleanupMinute())
        }

        /** The subjects left with no star and no tag once [tag] goes, without trashed ones (the trash is the trash's to empty). */
        private suspend fun losingOf(tag: String, names: Set<String>): List<String> {
            val stars = env.stars()
            val tags = env.assignments()
            val trashed = env.trashedNames()
            return names.filter { it !in stars && (tags[it].orEmpty() - tag).isEmpty() }
                .filterNot { trashed != null && it in trashed }
        }
    }

    /** The phone side of [Env]. Reads settings, Room and the trash; the act runs in [UserWrites]' FIFO and tells its result. */
    internal class AndroidEnv(private val context: Context) : Env {
        private val prefs = AppPreferences(context)
        private val unstar = UnstarGuard.AndroidEnv(context)
        override suspend fun rules() = unstar.rules()
        override suspend fun catalogue() = RecordingCatalog.allOrNull(context)
        override suspend fun superseded() = com.baba.callvault.data.recordings.SupersededOriginals.namesOrNull(context)
        override suspend fun stars() = FavouriteRepository.snapshot(context).toSet()
        override suspend fun assignments(): Map<String, Set<String>> {
            if (!TranscriptDatabase.exists(context)) return emptyMap()
            return TranscriptDatabase.get(context).tagDao().allAssignments().groupBy({ it.displayName }, { it.tag }).mapValues { it.value.toSet() }
        }
        override suspend fun trashedNames() = TrashedKeys.snapshotOrNull(context)?.names
        override suspend fun marked() = unstar.starred()
        override fun now() = System.currentTimeMillis()
        override fun cleanupHour() = prefs.getRetentionTimeHour()
        override fun cleanupMinute() = prefs.getRetentionTimeMinute()
        override fun record(line: SafeLine) = UsbDebuggingEvents.record(context, line)
        override fun debug(message: String) = AppLogger.w(TAG, message)

        override fun enqueue(act: Act, tag: String, subjects: Set<String>, done: () -> Unit) {
            UserWrites.write(context, UserWrites.Kind.TAGS, null) {
                try {
                    val result = when (act) {
                        // Never deleteEverywhere: only the held, untrashed carriers lose the tag (round 2 F1).
                        Act.DELETE_COLLECTION, Act.REMOVE_TAG, Act.REMOVE_FROM_COLLECTION -> TagRepository.removeFromMany(context, subjects, tag)
                    }
                    tell(act, tag, result)
                } finally {
                    done()
                }
            }
        }

        private fun tell(act: Act, tag: String, result: TagRepository.EditResult) {
            when (result) {
                is TagRepository.EditResult.Done -> {
                    CallEndLog.record(context, SafeLine.of(CollectionLines.COLLECTION_REMOVE, Arg.count(result.count)))
                    // A single chip removal is seen on the chip itself; a bulk one or a delete is told.
                    if (act == Act.DELETE_COLLECTION) UserWrites.tellText(context, context.getString(R.string.collection_deleted_toast, tag))
                    else if (act == Act.REMOVE_FROM_COLLECTION) UserWrites.tellText(
                        context, context.resources.getQuantityString(R.plurals.collection_removed_toast, result.count, result.count, tag),
                    )
                }
                is TagRepository.EditResult.Failed -> {
                    val op = if (act == Act.DELETE_COLLECTION) TagRepository.EditOp.DELETE else TagRepository.EditOp.REMOVE
                    CallEndLog.record(context, SafeLine.of(CollectionLines.COLLECTION_EDIT_FAILED, Arg.code(op), Arg.cls(result.error)))
                    val text = if (act == Act.DELETE_COLLECTION) R.string.collection_delete_failed else R.string.collection_remove_failed
                    UserWrites.tellText(context, context.getString(text, tag))
                }
            }
        }
    }

    private const val TAG = "CV:MarkRemoval"
}
