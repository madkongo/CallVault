/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import com.baba.callvault.data.AppPreferences
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import org.json.JSONObject

/**
 * What a settings file would do, worked out BEFORE anything is written (G09-A, design §2.3). Pure: built from the file's text
 * and a snapshot of the stored settings, so the dialog can say which deleting settings the file makes stricter and the apply
 * can check that nothing moved while the dialog was open.
 *
 * @property accepted every entry that passed [SettingsSchema], in the reader's type.
 * @property skipped the entries that did not, with why.
 * @property parseFailed the file was not a readable settings file (not JSON, or over [MAX_FILE_CHARS]).
 * @property deleting the lines where the file makes a deleting setting stricter than the stored one.
 * @property fromValues what each deleting key held when the plan was built, for the pinned apply.
 */
class SettingsImportPlan(
    val accepted: Map<String, Any>,
    val skipped: List<SettingsSchema.Parsed.Skipped>,
    val parseFailed: Boolean,
    val deleting: List<DeletingSettings.Line>,
    val fromValues: Map<String, Any?>,
) {
    /** The keys behind every stricter line: what "Import without these" leaves out. */
    val strictKeys: Set<String> get() = deleting.flatMapTo(LinkedHashSet()) { it.keys }

    /** The keys an apply skips for [skipKeys]: the link goes with either period it depends on (r2 M1). */
    fun effectiveSkips(skipKeys: Set<String>): Set<String> =
        if (DeletingSettings.RETENTION_LOCAL in skipKeys || DeletingSettings.RETENTION_DRIVE in skipKeys) {
            skipKeys + DeletingSettings.RETENTION_LINKED
        } else skipKeys

    /** What [applyPinned] did. */
    sealed interface Outcome {
        data class Applied(val count: Int) : Outcome
        /** A deleting setting moved since the plan was built: nothing was written and the caller asks again. */
        data object Changed : Outcome
        data object Unreadable : Outcome
        data object WriteFailed : Outcome
    }

    companion object {
        private const val TAG = "CV:SettingsExport"

        /**
         * Applies [plan] minus [skipKeys] in ONE write. Call it on the thread the Settings rows write on (`Main.immediate`), so
         * no row can write between the re-read and the write. Before writing it re-reads every deleting setting the plan was
         * built against; if any moved (the user changed it while the dialog was open) it writes nothing and returns
         * [Outcome.Changed].
         */
        fun applyPinned(preferences: AppPreferences, plan: SettingsImportPlan, skipKeys: Set<String>): Outcome {
            if (plan.parseFailed) {
                AppLogger.w(TAG, SafeLine.of(LibraryLines.IMPORT_SETTINGS_UNREADABLE).render())
                return Outcome.Unreadable
            }
            val now = preferences.currentSettings()
            val moved = plan.fromValues.any { (key, from) -> DeletingSettings.currentOf(key, now).takeIf { it !== DeletingSettings.UNKNOWN } != from }
            if (moved) {
                AppLogger.w(TAG, SafeLine.of(LibraryLines.IMPORT_SETTINGS_CHANGED_MEANWHILE).render())
                return Outcome.Changed
            }
            val skips = plan.effectiveSkips(skipKeys)
            val toWrite = plan.accepted.filterKeys { it !in skips }
            plan.skipped.forEach {
                AppLogger.w(TAG, SafeLine.of(LibraryLines.IMPORT_SETTINGS_SKIPPED, Arg.key(it.key), Arg.code(it.reason)).render())
            }
            val touchesTimeout = com.baba.callvault.services.recording.aftercall.AfterCallSettings.beforeImport(preferences.logContext(), now, toWrite)
            if (!preferences.applySettings(toWrite)) {
                AppLogger.w(TAG, SafeLine.of(LibraryLines.IMPORT_SETTINGS_WRITE_FAILED).render())
                return Outcome.WriteFailed
            }
            if (touchesTimeout) com.baba.callvault.services.recording.aftercall.AfterCallSettings.afterImport(preferences.logContext())
            val kept = plan.accepted.keys.count { it in skips }
            if (kept > 0) AppLogger.i(TAG, SafeLine.of(LibraryLines.IMPORT_SETTINGS_KEPT, Arg.count(kept)).render())
            AppLogger.i(TAG, SafeLine.of(LibraryLines.IMPORT_SETTINGS_DONE, Arg.count(toWrite.size)).render())
            // G12-A2 (N2-091): the report says an import happened and how much of it applied; the keys follow as "settings changed".
            runCatching {
                com.baba.callvault.system.diagnostics.CallEndLog.decision(
                    preferences.logContext(),
                    SafeLine.of(com.baba.callvault.utils.safelog.templates.DecisionLines.SETTINGS_IMPORT, Arg.count(toWrite.size), Arg.count(plan.skipped.size)),
                )
            }
            return Outcome.Applied(toWrite.size)
        }

        /** A settings file is a few KB; anything this large is not one. */
        const val MAX_FILE_CHARS = 1_048_576

        val EMPTY_FAILED = SettingsImportPlan(emptyMap(), emptyList(), true, emptyList(), emptyMap())

        fun build(json: String, stored: Map<String, Any?>): SettingsImportPlan {
            if (json.length > MAX_FILE_CHARS) return EMPTY_FAILED
            val settings = runCatching { JSONObject(json).let { it.optJSONObject("settings") ?: it } }.getOrNull() ?: return EMPTY_FAILED
            val accepted = LinkedHashMap<String, Any>()
            val skipped = ArrayList<SettingsSchema.Parsed.Skipped>()
            for (key in settings.keys()) {
                if (key !in SettingsSchema.RULES) continue
                val entry = settings.optJSONObject(key)
                if (entry == null) {
                    skipped += SettingsSchema.Parsed.Skipped(key, SettingsSchema.Reason.WRONG_TYPE)
                    continue
                }
                when (val parsed = SettingsSchema.parse(key, entry)) {
                    is SettingsSchema.Parsed.Accepted -> accepted[key] = parsed.value
                    is SettingsSchema.Parsed.Skipped -> skipped += parsed
                }
            }
            val withoutBadLink = dropInconsistentLink(accepted, skipped, stored)
            val deleting = DeletingSettings.linesFor(withoutBadLink, stored)
            val from = DeletingSettings.KEYS.associateWith { DeletingSettings.currentOf(it, stored).takeIf { v -> v !== DeletingSettings.UNKNOWN } }
            return SettingsImportPlan(withoutBadLink, skipped, false, deleting, from)
        }

        /**
         * The retention link is a dependent of the two periods (r2 M1). It is taken only when both periods came through (or
         * the file does not name them) and the periods that result are equal; otherwise it is skipped as `inconsistent`.
         */
        private fun dropInconsistentLink(
            accepted: Map<String, Any>,
            skipped: MutableList<SettingsSchema.Parsed.Skipped>,
            stored: Map<String, Any?>,
        ): Map<String, Any> {
            val link = accepted[DeletingSettings.RETENTION_LINKED] as? Boolean ?: return accepted
            if (!link) return accepted
            val periodSkipped = skipped.any { it.key == DeletingSettings.RETENTION_LOCAL || it.key == DeletingSettings.RETENTION_DRIVE }
            val local = (accepted[DeletingSettings.RETENTION_LOCAL] ?: DeletingSettings.currentOf(DeletingSettings.RETENTION_LOCAL, stored))
            val drive = (accepted[DeletingSettings.RETENTION_DRIVE] ?: DeletingSettings.currentOf(DeletingSettings.RETENTION_DRIVE, stored))
            if (!periodSkipped && local != DeletingSettings.UNKNOWN && local == drive) return accepted
            skipped += SettingsSchema.Parsed.Skipped(DeletingSettings.RETENTION_LINKED, SettingsSchema.Reason.INCONSISTENT)
            return accepted - DeletingSettings.RETENTION_LINKED
        }
    }
}
