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
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.FolderLookup
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingSource
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.FavouriteRepository
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.storage.UnstarRisk.Verdict
import com.baba.callvault.ui.common.RecordingLabel
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The only door for removing a star (BabApps #426): every unstar button goes through [toggle], which asks first when
 * the next clean-up would delete the recording ([UnstarRisk]). `UnstarGuardTest` fails if another file reaches the
 * stars. Re-starring never asks.
 *
 * The decision lives in [Core], behind the small [Env] interface, so it is tested on the JVM; [AndroidEnv] is the
 * only part that touches the phone. All of it runs off the main thread; only the dialog state is set on Main.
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
        val onDevice: Boolean,
        val onDrive: Boolean,
    )

    /** What the dialog needs: which recording, why we ask, and the scheduled clean-up time to name. */
    data class Ask(val displayName: String, val label: String, val verdict: Verdict, val hour: Int, val minute: Int)

    enum class Folder { DEVICE, DRIVE }

    /** Everything [Core] reads or writes. */
    interface Env {
        suspend fun rules(): UnstarRisk.Rules
        suspend fun catalogue(): List<RecordingEntry>?
        suspend fun starred(): Set<String>
        /**
         * The last-modified time of the file named [displayName] in [folder], or null when the folder is not set or
         * holds no such file. Throws when the folder cannot be read (the caller then asks, as unknown).
         */
        suspend fun lookup(folder: Folder, displayName: String): Long?
        fun now(): Long
        fun cleanupHour(): Int
        fun cleanupMinute(): Int
        suspend fun addStar(displayName: String)
        suspend fun removeStar(displayName: String)
        /** Always-on event line. MUST NOT carry a name, contact, number or exception message. */
        fun record(line: String)
        /** Debug-only detail (may carry the exception message). */
        fun debug(message: String)
    }

    class Core(
        private val env: Env,
        private val inFlight: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        private val onChecking: (Boolean) -> Unit = {},
    ) {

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
                onChecking(true)
                val verdict = try { verdictFor(subject) } finally { onChecking(false) }
                if (verdict == Verdict.SAFE) {
                    removeLogged(subject.displayName)
                    return null
                }
                env.record("unstar: asked (verdict=$verdict)")
                return Ask(subject.displayName, subject.label, verdict, env.cleanupHour(), env.cleanupMinute())
            } finally {
                inFlight.remove(subject.displayName)
            }
        }

        /** The user chose "Unstar" in the dialog. Logged after the removal, and as a failure when it fails. */
        suspend fun confirmUnstar(ask: Ask) {
            if (removeLogged(ask.displayName)) env.record("unstar: unstarred despite warning (verdict=${ask.verdict})")
        }

        /** Removes the star; a failure is logged (class only) and leaves the star in place. Returns whether it worked. */
        private suspend fun removeLogged(displayName: String): Boolean = try {
            env.removeStar(displayName)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            env.record("unstar: failed (${e.javaClass.simpleName})")
            env.debug("Unstar failed for '$displayName': ${e.message}")
            false
        }

        /** The user chose "Keep starred" (or dismissed the dialog). */
        fun keepStarred(ask: Ask) = env.record("unstar: kept starred (verdict=${ask.verdict})")

        /** Never throws except for cancellation: a failed read is [Verdict.UNKNOWN], so the user is asked. */
        private suspend fun verdictFor(subject: Subject): Verdict = try {
            decide(subject)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            env.record("unstar: check unknown (${e.javaClass.simpleName})")
            env.debug("Unstar check failed for '${subject.displayName}': ${e.message}")
            Verdict.UNKNOWN
        }

        private suspend fun decide(subject: Subject): Verdict {
            val rules = env.rules()
            if (rules.isOff) return Verdict.SAFE
            val catalogue = env.catalogue() ?: run {
                env.record("unstar: check unknown (catalog unreadable)")
                return Verdict.UNKNOWN
            }
            val sweepAt = RetentionScheduler.nextRunMillis(env.now(), env.cleanupHour(), env.cleanupMinute())
            val row = catalogue.firstOrNull { it.displayName == subject.displayName }
                ?: return UnstarRisk.forUntracked(
                    subject.displayName, subject.startedAtMillis, subject.lastModified,
                    subject.onDevice, subject.onDrive, rules, sweepAt,
                )
            var folderUnreadable = false
            suspend fun look(folder: Folder): Long? = try {
                env.lookup(folder, row.displayName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                folderUnreadable = true
                env.record("unstar: check unknown (${e.javaClass.simpleName})")
                env.debug("Unstar folder lookup failed for '${row.displayName}': ${e.message}")
                null
            }
            // Only a folder that can matter: the device folder is swept for untracked files in device-only mode with a
            // device period; the Drive folder with a Drive period. A file the sweep never touches needs no lookup.
            val sweepable = UnstarRisk.isSweepable(row.displayName, rules)
            val mirror = UnstarRisk.Mirror(
                deviceModified = if (sweepable && row.localUri == null && rules.target == StorageTarget.LOCAL && rules.localDays > 0) look(Folder.DEVICE) else null,
                driveModified = if (sweepable && row.driveUri == null && rules.driveDays > 0) look(Folder.DRIVE) else null,
            )
            val base = UnstarRisk.forCatalogued(row.displayName, catalogue, env.starred(), rules, sweepAt, mirror)
            // A folder that could not be read may hold a copy the sweep would delete: unknown, never "safe".
            return if (folderUnreadable) UnstarRisk.worst(base, Verdict.UNKNOWN) else base

        }
    }

    /** The phone side of [Env]. Every call runs inside [toggle]'s IO context. */
    private class AndroidEnv(private val context: Context) : Env {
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
        override suspend fun starred() = FavouriteRepository.snapshot(context).toSet()
        override suspend fun lookup(folder: Folder, displayName: String): Long? {
            val uri = (if (folder == Folder.DEVICE) prefs.getRecordingFolderUri() else prefs.getDriveFolderUri()) ?: return null
            return FolderLookup.lastModifiedOf(context, uri, displayName)
        }
        override fun now() = System.currentTimeMillis()
        override fun cleanupHour() = prefs.getRetentionTimeHour()
        override fun cleanupMinute() = prefs.getRetentionTimeMinute()
        override suspend fun addStar(displayName: String) = FavouriteRepository.add(context, displayName)
        override suspend fun removeStar(displayName: String) = FavouriteRepository.remove(context, displayName)
        override fun record(line: String) = UsbDebuggingEvents.record(context, line)
        override fun debug(message: String) = AppLogger.w(TAG, message)
    }

    private val checking = MutableStateFlow(0)

    /** How many unstar checks run now; above 0 the star buttons show they are busy instead of looking dead. */
    val checkingCount: StateFlow<Int> = checking

    private fun core(context: Context) = Core(
        AndroidEnv(context.applicationContext), inFlight,
        onChecking = { on -> checking.update { if (on) it + 1 else (it - 1).coerceAtLeast(0) } },
    )

    private fun subjectOf(item: RecordingItem) = Subject(
        displayName = item.displayName,
        label = listOfNotNull(RecordingLabel.of(item) ?: RecordingLabel.forName(item.displayName), item.displayDate).joinToString(", "),
        startedAtMillis = item.startedAtMillis,
        lastModified = item.lastModified,
        onDevice = item.source != RecordingSource.DRIVE,
        onDrive = item.source != RecordingSource.LOCAL,
    )

    /** See [Core.toggle]. Off the main thread throughout; the caller sets dialog state from the result. */
    suspend fun toggle(context: Context, item: RecordingItem, currentlyStarred: Boolean): Ask? =
        withContext(Dispatchers.IO) { core(context).toggle(subjectOf(item), currentlyStarred) }

    suspend fun confirmUnstar(context: Context, ask: Ask) = withContext(Dispatchers.IO) { core(context).confirmUnstar(ask) }

    suspend fun keepStarred(context: Context, ask: Ask) = withContext(Dispatchers.IO) { core(context).keepStarred(ask) }
}
