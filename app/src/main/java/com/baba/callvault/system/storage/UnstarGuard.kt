/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.FavouriteRepository
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.storage.UnstarRisk.Kind
import com.baba.callvault.ui.common.RecordingLabel
import com.baba.callvault.ui.common.RecordingWhen
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RescueLines
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The only door for removing a star (BabApps #426): every unstar button goes through [toggle], which asks first when
 * the next clean-up could delete the recording ([UnstarRisk]). `UnstarGuardTest` fails if another file reaches the
 * stars. Re-starring never asks.
 *
 * Since #690 a tag (a collection) keeps a call from the clean-up like a star, so this is also the only door for removing a
 * tag: [removeTag], [removeFromCollection] and [deleteCollection] judge the calls that lose their LAST mark ([MarkRemoval]),
 * with the same in-flight set, so an unstar and a tag removal on one call never run their checks at once. Unstarring a
 * call that still carries a tag is safe (it stays kept) and never asks (D22).
 *
 * The decision lives in [Core], behind the small [Env] interface, so it is tested on the JVM; [AndroidEnv] is the
 * only part that touches the phone. It reads settings and the catalogue only (no storage-folder access), runs off the
 * main thread, and only the dialog state is set on Main.
 */
object UnstarGuard {

    private const val TAG = "CV:UnstarGuard"

    /** Recordings with a check in flight, so a double tap does not run two. */
    private val inFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** What the check needs to know about the recording in hand. [label] is what the list shows (contact or number, date). */
    data class Subject(
        val displayName: String,
        val label: String,
        val startedAtMillis: Long?,
        val lastModified: Long,
    )

    /**
     * What the dialog needs: which recording, why we ask, and the scheduled clean-up to name. [nextSweepAtMillis] is the
     * scheduler's own next-run instant ([RetentionScheduler.nextRunMillis]); the dialog names its day and time from it
     * ([UnstarWhen], O1, BabApps #441). [hour] and [minute] stay for working the next run out again when that instant is stale.
     */
    data class Ask(
        val displayName: String,
        val label: String,
        val startedAtMillis: Long?,
        val verdict: UnstarRisk.Verdict,
        val hour: Int,
        val minute: Int,
        val nextSweepAtMillis: Long,
    )

    /** Everything [Core] reads or writes. */
    interface Env {
        suspend fun rules(): UnstarRisk.Rules
        suspend fun catalogue(): List<RecordingEntry>?
        /** Every name the clean-up spares as marked: stars, tags and what the sidecar cache keeps. */
        suspend fun starred(): Set<String>
        /** The tags [displayName] carries now; a call with one stays kept when its star goes (#690 D22). */
        suspend fun tagsOf(displayName: String): Set<String> = emptySet()
        fun now(): Long
        fun cleanupHour(): Int
        fun cleanupMinute(): Int
        suspend fun addStar(displayName: String)
        suspend fun removeStar(displayName: String)
        /** Always-on event line. MUST NOT carry a name, contact, number or exception message. */
        fun record(line: SafeLine)
        /** Debug-only detail (may carry the exception message). */
        fun debug(message: String)
    }

    class Core(private val env: Env, private val inFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()) {

        /**
         * Stars [subject], or unstars it. Returns null when it did what was asked (or ignored a repeat tap), or an
         * [Ask] when an unstar needs the user's answer first (nothing has changed then).
         */
        suspend fun toggle(subject: Subject, currentlyStarred: Boolean): Ask? {
            if (!inFlight.add(subject.displayName)) return null
            try {
                if (!currentlyStarred) {
                    env.addStar(subject.displayName)
                    return null
                }
                val verdict = if (stillTagged(subject.displayName)) UnstarRisk.Verdict.SAFE else verdictFor(subject)
                if (verdict.kind == Kind.SAFE) {
                    removeLogged(subject.displayName)
                    return null
                }
                env.record(SafeLine.of(RescueLines.UNSTAR_ASKED, Arg.code(verdict.kind)))
                val hour = env.cleanupHour()
                val minute = env.cleanupMinute()
                return Ask(subject.displayName, subject.label, RecordingWhen.millisOf(subject.startedAtMillis, subject.lastModified), verdict, hour, minute, RetentionScheduler.nextRunMillis(env.now(), hour, minute))
            } finally {
                inFlight.remove(subject.displayName)
            }
        }

        /** The user chose "Unstar" in the dialog. Logged after the removal, and as a failure when it fails. */
        suspend fun confirmUnstar(ask: Ask) {
            if (removeLogged(ask.displayName)) env.record(SafeLine.of(RescueLines.UNSTAR_UNSTARRED, Arg.code(ask.verdict.kind)))
        }

        /** Removes the star; a failure is logged (class only) and leaves the star in place. Returns whether it worked. */
        private suspend fun removeLogged(displayName: String): Boolean = try {
            env.removeStar(displayName)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            env.record(SafeLine.of(RescueLines.UNSTAR_FAILED, Arg.cls(e)))
            env.debug("Unstar failed for '$displayName': ${e.message}")
            false
        }

        /** The user chose "Keep starred" (or dismissed the dialog). */
        fun keepStarred(ask: Ask) = env.record(SafeLine.of(RescueLines.UNSTAR_KEPT, Arg.code(ask.verdict.kind)))

        /** Whether the call keeps a tag once its star goes (#690 D22). A failed read is "no": the call is judged, which only over-asks. */
        private suspend fun stillTagged(displayName: String): Boolean = try {
            env.tagsOf(displayName).isNotEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            env.debug("Could not read the tags of '$displayName': ${e.message}")
            false
        }

        /** Never throws except for cancellation: a failed read is UNKNOWN, so the user is asked. */
        private suspend fun verdictFor(subject: Subject): UnstarRisk.Verdict = try {
            decide(subject)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            env.record(SafeLine.of(RescueLines.UNSTAR_CHECK_UNKNOWN, Arg.cls(e)))
            env.debug("Unstar check failed for '${subject.displayName}': ${e.message}")
            UnstarRisk.Verdict.UNKNOWN
        }

        private suspend fun decide(subject: Subject): UnstarRisk.Verdict {
            val rules = env.rules()
            if (rules.isOff) return UnstarRisk.Verdict.SAFE
            val catalogue = env.catalogue()
            if (catalogue == null) env.record(SafeLine.of(RescueLines.UNSTAR_CATALOG_UNREADABLE))
            val sweepAt = RetentionScheduler.nextRunMillis(env.now(), env.cleanupHour(), env.cleanupMinute())
            val rowDates = listOf(subject.lastModified) +
                listOfNotNull(catalogue?.firstOrNull { it.displayName == subject.displayName }?.lastModified)
            val starred = if (rules.capBytes > 0L) env.starred() else emptySet()
            return UnstarRisk.judge(subject.displayName, subject.startedAtMillis, rowDates, catalogue, starred, rules, sweepAt, env.now())
        }
    }

    /** The phone side of [Env]. Every call runs inside [toggle]'s IO context. */
    internal class AndroidEnv(private val context: Context) : Env {
        private val prefs = AppPreferences(context)
        override suspend fun rules() = UnstarRisk.Rules(
            localDays = prefs.getRetentionLocalDays(),
            driveDays = prefs.getRetentionDriveDays(),
            capBytes = prefs.getStorageCapBytes(),
            target = prefs.getStorageTarget(),
            template = prefs.getFileNameTemplate(),
            mergedNames = RecordingDatabase.get(context).mergePartDao().allMergedNames().toSet(),
        )
        override suspend fun catalogue() = RecordingCatalog.allOrNull(context)
        /**
         * The names the clean-up would spare as marked: the database stars, plus what [DurableKeep] protects by the sidecars it
         * ALREADY knows (the cache the sweep keeps), so the question and the sweep agree (BabApps #426, #431). Nothing is read from
         * storage on a tap: the keep is asked for with no candidate bases, so it lists the folder once and reads no sidecar. A
         * call whose sidecar is not cached yet counts as unprotected, which only makes the question ask more often. With no keep
         * rule (a folder that cannot be listed) the database stars are the floor.
         */
        override suspend fun starred(): Set<String> {
            val tagged = if (TranscriptDatabase.exists(context)) TranscriptDatabase.get(context).tagDao().allTagged().toSet() else emptySet()
            val stars = FavouriteRepository.snapshot(context).toSet() + tagged
            val keep = DurableKeep.load(context, prefs.getRecordingFolderUri(), readBases = emptySet()) ?: return stars
            val catalogue = RecordingCatalog.allOrNull(context) ?: return stars
            return stars + catalogue.filter { keep.protectsEntry(context, it, it.localUri, it.localSizeBytes) }.map { it.displayName }
        }
        override suspend fun tagsOf(displayName: String): Set<String> =
            if (TranscriptDatabase.exists(context)) TranscriptDatabase.get(context).tagDao().tagsFor(displayName).toSet() else emptySet()
        override fun now() = System.currentTimeMillis()
        override fun cleanupHour() = prefs.getRetentionTimeHour()
        override fun cleanupMinute() = prefs.getRetentionTimeMinute()
        override suspend fun addStar(displayName: String) = FavouriteRepository.add(context, displayName)
        override suspend fun removeStar(displayName: String) = FavouriteRepository.remove(context, displayName)
        override fun record(line: SafeLine) = UsbDebuggingEvents.record(context, line)
        override fun debug(message: String) = AppLogger.w(TAG, message)
    }

    private fun core(context: Context) = Core(AndroidEnv(context.applicationContext), inFlight)

    private fun subjectOf(item: RecordingItem) = Subject(
        displayName = item.displayName,
        label = RecordingLabel.of(item) ?: RecordingLabel.forName(item.displayName),
        startedAtMillis = item.startedAtMillis,
        lastModified = item.lastModified,
    )

    /** See [Core.toggle]. Off the main thread throughout; the caller sets dialog state from the result. */
    suspend fun toggle(context: Context, item: RecordingItem, currentlyStarred: Boolean): Ask? =
        withContext(Dispatchers.IO) { core(context).toggle(subjectOf(item), currentlyStarred) }

    suspend fun confirmUnstar(context: Context, ask: Ask) = withContext(Dispatchers.IO) { core(context).confirmUnstar(ask) }

    suspend fun keepStarred(context: Context, ask: Ask) = withContext(Dispatchers.IO) { core(context).keepStarred(ask) }

    private fun marks(context: Context) = MarkRemoval.Core(MarkRemoval.AndroidEnv(context.applicationContext), inFlight)

    /** The playback screen's chip: takes [tag] off one call, asking first when that was its last mark at risk (#690 D20). */
    suspend fun removeTag(context: Context, displayName: String, tag: String): MarkRemoval.Outcome =
        withContext(Dispatchers.IO) { marks(context).begin(MarkRemoval.Act.REMOVE_TAG, tag, setOf(displayName)) }

    /** "Remove from <name>" in a collection's selection mode (#690 O2). */
    suspend fun removeFromCollection(context: Context, displayNames: Set<String>, tag: String): MarkRemoval.Outcome =
        withContext(Dispatchers.IO) { marks(context).begin(MarkRemoval.Act.REMOVE_FROM_COLLECTION, tag, displayNames) }

    /** Deletes the collection [tag] (every call keeps its recording, only the tag goes), asking first (#690 D8, D20). */
    suspend fun deleteCollection(context: Context, tag: String): MarkRemoval.Outcome =
        withContext(Dispatchers.IO) { marks(context).begin(MarkRemoval.Act.DELETE_COLLECTION, tag, emptySet()) }

    /** "Remove anyway" on a mark-removal ask. */
    suspend fun confirmMarks(context: Context, ask: MarkRemoval.Ask) = withContext(Dispatchers.IO) { marks(context).confirm(ask) }

    /** "Keep them", or a dismiss, on a mark-removal ask: nothing changes. */
    suspend fun keepMarks(context: Context, ask: MarkRemoval.Ask) = withContext(Dispatchers.IO) { marks(context).keep(ask) }
}
