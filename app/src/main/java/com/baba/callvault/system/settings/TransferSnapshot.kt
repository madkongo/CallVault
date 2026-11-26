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
 * Using it applies everything EXCEPT the settings that delete recordings ([DELETING_KEYS]): a clean-up armed on a phone the
 * user has not set up yet would run silently on whatever folder they pick later. They are asked for in Settings, where
 * the import path is the one that confirms such settings.
 */
object TransferSnapshot {

    private const val TAG = "CV:TransferSnapshot"
    private const val DIR = "transfer"
    private const val FILE = "settings.json"
    private const val STATE_FILE = "cv_transfer_snapshot"
    private const val KEY_PENDING = "offer_pending"
    private const val DEBOUNCE_MS = 2_000L

    /** Settings that make the app delete or drop recordings on its own; never applied by the snapshot card. */
    val DELETING_KEYS: Set<String> = setOf(
        "retention_linked", "retention_local_days", "retention_drive_days", "storage_cap_bytes",
        // Not deleting by age, but a call that is silently never kept: a short minimum drops calls, and the after-call mode can discard them.
        "min_duration_seconds", "after_call_mode",
    )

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

    /** The user said yes: applies the snapshot's settings except [DELETING_KEYS]. Returns how many were applied, or -1. */
    fun use(context: Context): Int {
        val app = context.applicationContext
        val json = runCatching { file(app).readText() }.getOrNull() ?: return -1
        val filtered = runCatching {
            val root = org.json.JSONObject(json)
            val settings = root.optJSONObject("settings") ?: return@runCatching null
            DELETING_KEYS.forEach { settings.remove(it) }
            root.toString()
        }.getOrNull() ?: return -1
        val prefs = AppPreferences(app)
        val voipBefore = prefs.isVoipRecordingEnabled()
        val applied = prefs.importFromJson(filtered)
        state(app).edit().putBoolean(KEY_PENDING, false).commit()
        if (applied > 0) SettingsReconcile.afterImport(voipBefore, SettingsReconcile.effectsFor(app))
        return applied
    }

    /** The user said no: the offer closes for good and the snapshot starts following the new phone's settings. */
    fun dismiss(context: Context) {
        state(context).edit().putBoolean(KEY_PENDING, false).commit()
        schedule(context.applicationContext)
    }
}

/** Writes the settings snapshot, once the changes that queued it have settled (see [TransferSnapshot.install]). */
class TransferSnapshotWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        TransferSnapshot.write(applicationContext)
        return Result.success()
    }
}
