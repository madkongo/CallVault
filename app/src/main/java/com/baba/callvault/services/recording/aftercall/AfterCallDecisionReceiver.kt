/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.aftercall

import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.trash.TrashKey
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.runBlocking

/**
 * Keep / Delete / Undo on the after-call notification. Not exported: only our own notification can send it.
 *
 * The answer is carried in the Intent's DATA, never in an extra: PendingIntent identity ignores extras, so
 * two questions whose intents differed only by an extra would be one PendingIntent, and Keep on the first
 * call's notification would act on the second call's recording.
 */
class AfterCallDecisionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val name = intent.data?.takeIf { it.scheme == DATA_SCHEME }?.schemeSpecificPart ?: return
        val app = context.applicationContext
        val pending = goAsync()
        // Off the main thread: every answer commits to the store, and Undo reads the duration.
        Thread {
            try {
                applyAction(app, action, name, trashKeysOf(intent, name), intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1).takeIf { it >= 0 })
            } catch (e: Exception) {
                AppLogger.e(TAG, "The after-call answer could not be applied", e)
            } finally {
                pending.finish()
            }
        }.apply { isDaemon = true; this.name = "cv-after-call" }.start()
    }

    companion object {
        /**
         * Carries out one answer. Delete is refused while the phone is locked (C77): the lock screen can show
         * the question, and anyone holding the phone must not be able to delete the call without unlocking.
         * The question stays in place, so the same button works once the phone is unlocked. Keep and Undo are
         * not destructive and are never refused.
         */
        internal fun applyAction(
            context: Context, action: String, name: String,
            trashKeys: List<TrashKey> = emptyList(), notificationId: Int? = null,
        ) = applyAction(context, action, name, isLocked = { isDeviceLocked(context) }, sleep = Thread::sleep, trashKeys = trashKeys, notificationId = notificationId)

        private fun isDeviceLocked(context: Context): Boolean =
            runCatching { context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked }.getOrNull() == true

        /**
         * [isLocked] and [sleep] are injectable for tests. A locked phone is re-checked for a short while
         * (C77, Android 14): the system delivers the authenticated Delete about 60 ms after the unlock, when
         * the keyguard state can still read locked. A phone that stays locked is refused, and the question is
         * put back, because the system may have taken it out of the shade when the action was tapped.
         */
        internal fun applyAction(
            context: Context,
            action: String,
            name: String,
            isLocked: () -> Boolean,
            sleep: (Long) -> Unit,
            trashKeys: List<TrashKey> = emptyList(),
            notificationId: Int? = null,
        ) {
            when (action) {
                ACTION_KEEP -> AfterCallDecision.keepAndTell(context, name)
                ACTION_DELETE -> {
                    if (AfterCallPolicy.shouldRefuseDelete(AfterCallPolicy.isLockedAfterSettling(isLocked, sleep))) {
                        AppLogger.i(TAG, "Delete on the after-call question refused: the phone is locked")
                        AfterCallDecisions.peek(context, name)?.let { AfterCallNotifier.postQuestion(context, it) }
                        return
                    }
                    AfterCallDecision.delete(context, name)
                }
                ACTION_UNDO -> AfterCallDecision.undoAndTell(context, name)
                // Not refused while locked either: a restore is not destructive.
                ACTION_UNDO_TRASH -> runBlocking { AfterCallDecision.undoTrashAndTell(context, name, trashKeys, notificationId) }
                ACTION_DISMISSED -> AfterCallDecision.dismissed(context, name)
                else -> AppLogger.w(TAG, "Unknown after-call action ignored")
            }
        }

        private const val TAG = "CV:AfterCall"
        private const val DATA_SCHEME = "callvault-aftercall"

        const val ACTION_KEEP = "com.baba.callvault.action.AFTER_CALL_KEEP"
        const val ACTION_DELETE = "com.baba.callvault.action.AFTER_CALL_DELETE"
        const val ACTION_UNDO = "com.baba.callvault.action.AFTER_CALL_UNDO"
        const val ACTION_DISMISSED = "com.baba.callvault.action.AFTER_CALL_DISMISSED"
        const val ACTION_UNDO_TRASH = "com.baba.callvault.action.AFTER_CALL_UNDO_TRASH"
        private const val EXTRA_TRASH_KEYS = "com.baba.callvault.extra.TRASH_KEYS"
        private const val EXTRA_NOTIFICATION_ID = "com.baba.callvault.extra.NOTIFICATION_ID"

        /** The "Moved to trash" Undo: the name rides in the data URI, each key as "kind:trashedAt" (#539 U8). */
        fun undoTrashIntent(context: Context, displayName: String, notificationId: Int, keys: List<TrashKey>): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                notificationId,
                Intent(context, AfterCallDecisionReceiver::class.java)
                    .setAction(ACTION_UNDO_TRASH)
                    .setData(dataUriFor(displayName))
                    .putStringArrayListExtra(EXTRA_TRASH_KEYS, ArrayList(keys.filter { it.displayName == displayName }.map { "${it.kind.name}:${it.trashedAt}" }))
                    .putExtra(EXTRA_NOTIFICATION_ID, notificationId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        /** The keys an Undo intent carries; one that does not parse is dropped (and then counts as not restored). */
        internal fun trashKeysOf(intent: Intent, name: String): List<TrashKey> =
            intent.getStringArrayListExtra(EXTRA_TRASH_KEYS).orEmpty().mapNotNull { text ->
                val kind = runCatching { TrashKind.valueOf(text.substringBefore(':')) }.getOrNull()
                val at = text.substringAfter(':', "").toLongOrNull()
                if (kind == null || at == null) null else TrashKey(name, kind, at)
            }

        /** The recording's identity on an Intent: an opaque URI, so the name survives any character in it. */
        fun dataUriFor(displayName: String): Uri = Uri.fromParts(DATA_SCHEME, displayName, null)

        fun pendingIntent(context: Context, action: String, displayName: String, requestCode: Int): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                requestCode,
                Intent(context, AfterCallDecisionReceiver::class.java)
                    .setAction(action)
                    .setData(dataUriFor(displayName)),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
    }
}
