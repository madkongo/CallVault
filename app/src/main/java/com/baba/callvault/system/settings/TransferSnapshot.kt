/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.system.settings

import android.content.Context
import android.content.SharedPreferences
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.settings.DeletingSettings
import com.baba.callvault.data.settings.SettingsImportPlan
import com.baba.callvault.ui.viewmodels.SettingsReconcile
import com.baba.callvault.utils.AppLogger
import java.io.File
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * The settings that travel to a new phone (BabApps #431, F4-4). The data-extraction rules let ONLY `transcripts.db` and
 * `files/transfer/` ride a device-to-device transfer; this is what is in `files/transfer/`: the in-app export
 * ([AppPreferences.exportToJson], so only [AppPreferences.EXPORTABLE_KEYS], never pairing, transport or folder state),
 * rewritten whenever one of those settings changes.
 *
 * On the new phone the preferences are empty, so [noteFirstLaunch] (at app start, before anything writes a setting) sees
 * a snapshot and no settings and remembers that one is on offer. Home then asks once: "Settings from your old phone were
 * found. Use them?". While an offer is open the snapshot is never rewritten, or the empty settings of the new phone would
 * replace it before the user answered.
 *
 * Using it (stage 1) applies everything EXCEPT the settings the old phone makes STRICTER about deleting ([DeletingSettings]): a
 * clean-up armed on a phone the user has not set up yet would run silently on whatever folder they pick later. When there are
 * such settings the offer stays open as stage 2 (G09-A, design §2.7), and Home asks about exactly those, in the same words
 * as the Settings import dialog: "Use my old phone's" or "Keep this phone's". Nothing is dropped without being asked.
 */
object TransferSnapshot {

    private const val TAG = "CV:TransferSnapshot"
    private const val DIR = "transfer"
    private const val FILE = "settings.json"
    private const val STATE_FILE = "cv_transfer_snapshot"
    private const val KEY_PENDING = "offer_pending"
    private const val KEY_STAGE = "offer_stage"
    private const val KEY_STAGE_SINCE = "offer_stage_since"
    private const val KEY_NOTICE = "offer_notice"
    private const val STAGE_DELETING = "deleting"

    /** A stage 2 nobody answered for this long is closed, keeping this phone's values (r3 L3). */
    const val STAGE_EXPIRY_MS = 14L * 24 * 60 * 60 * 1000

    /** What the card shows. */
    sealed interface Card {
        data object Hidden : Card
        data object Offer : Card
        /** Stage 2: the old phone's deleting settings that are stricter than this phone's. */
        data class Deleting(val lines: List<DeletingSettings.Line>) : Card
        /** One notice, shown until the user taps OK: the clean-up settings were not used. */
        data class Notice(val unreadable: Boolean) : Card
    }
    private const val DEBOUNCE_MS = 2_000L

    /** Settings that make the app delete or drop recordings on its own; asked about, never applied silently, by the card. */
    val DELETING_KEYS: Set<String> = DeletingSettings.KEYS

    private const val WORK_NAME = "cv_transfer_snapshot"
    @Volatile private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    fun file(context: Context): File = File(File(context.filesDir, DIR), FILE)

    private fun state(context: Context) = context.applicationContext.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE)

    fun isOfferPending(context: Context): Boolean = state(context).getBoolean(KEY_PENDING, false) && file(context).isFile

    /** At app start, before any setting is written: a snapshot with no settings of our own is an offer from the old phone. */
    fun noteFirstLaunch(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)
        val fresh = prefs.all.keys.none { it in AppPreferences.EXPORTABLE_KEYS }
        if (fresh && file(context).isFile && !state(context).contains(KEY_PENDING)) {
            state(context).edit().putBoolean(KEY_PENDING, true).commit()
            AppLogger.i(TAG, "A settings snapshot from an old phone is on offer")
        }
    }

    /** Writes the snapshot now (off the main thread). Skipped while an offer is open. Returns whether it wrote. */
    fun write(context: Context): Boolean {
        if (isOfferPending(context)) return false
        return runCatching {
            val target = file(context)
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "$FILE.tmp")
            tmp.writeText(AppPreferences(context).exportToJson())
            if (!tmp.renameTo(target)) error("could not replace the snapshot")
            true
        }.onFailure { AppLogger.w(TAG, "Could not write the settings snapshot: ${it.javaClass.simpleName}") }.getOrDefault(false)
    }

    /** Keeps the snapshot current: a change to any exportable setting rewrites it shortly after (coalesced). */
    fun install(context: Context) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)
        val l = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key != null && key in AppPreferences.EXPORTABLE_KEYS) schedule(app)
        }
        listener = l // SharedPreferences holds listeners weakly
        prefs.registerOnSharedPreferenceChangeListener(l)
    }

    private fun schedule(context: Context) {
        // One queued write, replaced by each newer change: the last change inside the window is the one written.
        runCatching {
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME, ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<TransferSnapshotWorker>().setInitialDelay(DEBOUNCE_MS, TimeUnit.MILLISECONDS).build(),
            )
        }.onFailure { AppLogger.w(TAG, "Could not queue the settings snapshot: ${it.javaClass.simpleName}") }
    }

    /** The snapshot's text, or null when it cannot be read. Call it off the main thread. */
    fun readSnapshot(context: Context): String? = runCatching { file(context.applicationContext).readText() }.getOrNull()

    /**
     * The user said yes (stage 1): applies everything the old phone's file holds except the settings it makes stricter about
     * deleting. When there are such settings the offer stays open as stage 2; otherwise it closes. Returns how many settings
     * were applied, or -1 when the snapshot cannot be read. Call it on the thread the rows write on (`Main.immediate`).
     */
    fun use(context: Context, json: String? = readSnapshot(context)): Int {
        val app = context.applicationContext
        if (json == null) return -1
        val prefs = AppPreferences(app)
        val plan = SettingsImportPlan.build(json, prefs.currentSettings())
        if (plan.parseFailed) return -1
        val before = SettingsReconcile.ImportBefore.read(prefs)
        val outcome = SettingsImportPlan.applyPinned(prefs, plan, plan.strictKeys)
        val applied = (outcome as? SettingsImportPlan.Outcome.Applied)?.count ?: return -1
        if (plan.deleting.isNotEmpty()) {
            state(app).edit().putString(KEY_STAGE, STAGE_DELETING).putLong(KEY_STAGE_SINCE, System.currentTimeMillis()).commit()
        } else {
            closeOffer(app)
        }
        if (applied > 0) SettingsReconcile.afterImport(before, SettingsReconcile.effectsFor(app))
        return applied
    }

    /** What Home shows now. Closes a stage 2 that waited past [STAGE_EXPIRY_MS], and a stage 2 that can no longer be read. */
    fun card(context: Context, nowMs: Long = System.currentTimeMillis()): Card {
        val app = context.applicationContext
        val st = state(app)
        if (st.getBoolean(KEY_NOTICE, false)) return Card.Notice(unreadable = st.getBoolean(KEY_NOTICE_UNREADABLE, false))
        if (!isOfferPending(app)) return Card.Hidden
        if (st.getString(KEY_STAGE, null) != STAGE_DELETING) return Card.Offer
        val since = st.getLong(KEY_STAGE_SINCE, 0L)
        // A clock moved back gives a negative age and never expires early; one moved forward can only close it early,
        // which keeps this phone's values.
        if (since > 0L && nowMs - since >= STAGE_EXPIRY_MS) {
            closeWithNotice(app, unreadable = false)
            return Card.Notice(unreadable = false)
        }
        val json = readSnapshot(app)
        val plan = json?.let { SettingsImportPlan.build(it, AppPreferences(app).currentSettings()) }
        if (plan == null || plan.parseFailed) {
            closeWithNotice(app, unreadable = true)
            return Card.Notice(unreadable = true)
        }
        if (plan.deleting.isEmpty()) {
            closeOffer(app)
            return Card.Hidden
        }
        return Card.Deleting(plan.deleting)
    }

    /**
     * Stage 2, "Use my old phone's": writes only the deleting settings the dialog named, so settings the user changed since
     * stage 1 are never overwritten. The tap on this button is the confirmation. Call it on `Main.immediate`.
     * Returns whether the answer was applied; false means the lines differ from what [shown] named (a setting moved since the card was built), nothing was written, and the card re-derives its lines.
     */
    fun useDeleting(context: Context, shown: List<DeletingSettings.Line>, json: String? = readSnapshot(context)): Boolean {
        val app = context.applicationContext
        if (json == null) return false
        val prefs = AppPreferences(app)
        val plan = SettingsImportPlan.build(json, prefs.currentSettings())
        if (plan.parseFailed || plan.deleting != shown) return false
        val before = SettingsReconcile.ImportBefore.read(prefs)
        // Only the keys behind the stricter lines, plus the link that goes with the periods.
        val allowed = plan.strictKeys.let { strict ->
            if (DeletingSettings.RETENTION_LOCAL in strict || DeletingSettings.RETENTION_DRIVE in strict) strict + DeletingSettings.RETENTION_LINKED else strict
        }
        val outcome = SettingsImportPlan.applyPinned(prefs, plan, plan.accepted.keys - allowed)
        if (outcome == SettingsImportPlan.Outcome.Changed) return false
        if (outcome is SettingsImportPlan.Outcome.Applied) {
            closeOffer(app)
            if (outcome.count > 0) SettingsReconcile.afterImport(before, SettingsReconcile.effectsFor(app))
            return true
        }
        return false
    }

    /** Stage 2, "Keep this phone's": nothing is written; the offer closes and snapshot writes resume. */
    fun keepThisPhone(context: Context) = closeOffer(context.applicationContext)

    /** The user tapped OK on a notice. */
    fun noticeSeen(context: Context) {
        state(context.applicationContext).edit().remove(KEY_NOTICE).remove(KEY_NOTICE_UNREADABLE).commit()
    }

    private const val KEY_NOTICE_UNREADABLE = "offer_notice_unreadable"

    private fun closeOffer(app: Context) {
        state(app).edit().putBoolean(KEY_PENDING, false).remove(KEY_STAGE).remove(KEY_STAGE_SINCE).commit()
        schedule(app)
    }

    private fun closeWithNotice(app: Context, unreadable: Boolean) {
        state(app).edit().putBoolean(KEY_PENDING, false).remove(KEY_STAGE).remove(KEY_STAGE_SINCE)
            .putBoolean(KEY_NOTICE, true).putBoolean(KEY_NOTICE_UNREADABLE, unreadable).commit()
        schedule(app)
    }

    /** The user said no: the offer closes for good and the snapshot starts following the new phone's settings. */
    fun dismiss(context: Context) = closeOffer(context.applicationContext)
}

/** Writes the settings snapshot, once the changes that queued it have settled (see [TransferSnapshot.install]). */
class TransferSnapshotWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        TransferSnapshot.write(applicationContext)
        return Result.success()
    }
}
