/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.baba.callvault.MainActivity
import com.baba.callvault.ProcessScope
import com.baba.callvault.ui.navigation.NotificationDestination
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines
import kotlinx.coroutines.launch

/**
 * The user's own answer to the missed-before-unlock notice (4743), N2-019 r4 MEDIUM-C: a swipe (its delete intent) or a tap (its content intent) says
 * it was seen, and the told record ([UnlockToldRecord]) is dropped then, so a later restart does not say it again. Both intents carry the notice's
 * two boots; one that no longer matches the record (a newer notice replaced it) changes nothing.
 */
internal object MissedNoticeSeen {
    private const val EXTRA_BOOT = "com.baba.callvault.extra.MISSED_NOTICE_BOOT"
    private const val EXTRA_ABOUT = "com.baba.callvault.extra.MISSED_NOTICE_ABOUT"
    private const val SCHEME = "callvault-missed"
    private const val SWIPE_REQUEST_CODE = 4743

    private fun identify(intent: Intent, boot: Long, about: Long): Intent = intent
        .setData(Uri.parse("$SCHEME://notice/$boot/$about"))
        .putExtra(EXTRA_BOOT, boot).putExtra(EXTRA_ABOUT, about)

    /** The notice's delete intent: an explicit broadcast to [MissedNoticeSwipeReceiver], one PendingIntent per notice (its data names the boots). */
    fun swipeIntent(context: Context, postedBootWallMs: Long, aboutBootWallMs: Long): PendingIntent = PendingIntent.getBroadcast(
        context, SWIPE_REQUEST_CODE,
        identify(Intent(context, MissedNoticeSwipeReceiver::class.java).setPackage(context.packageName), postedBootWallMs, aboutBootWallMs),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** The notice's tap: the status card, as every health notice opens it, plus the two boots. */
    fun openIntent(context: Context, postedBootWallMs: Long, aboutBootWallMs: Long): PendingIntent = PendingIntent.getActivity(
        context, NotificationDestination.Status.requestCode,
        identify(
            Intent(context, MainActivity::class.java).apply {
                setPackage(context.packageName)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(NotificationDestination.EXTRA, NotificationDestination.Status.key)
            },
            postedBootWallMs, aboutBootWallMs,
        ),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** Drops the told record when [intent] is the swipe or the tap of the notice it describes. Off the main thread. */
    @androidx.annotation.WorkerThread
    suspend fun forgetFrom(app: Context, intent: Intent?) {
        val (boot, about) = bootsOf(intent) ?: return
        val record = UnlockToldRecord.read(app) ?: return
        if (!BootUnlockGap.sameBoot(record.bootWallMs, boot) || !BootUnlockGap.sameBoot(record.aboutBootWallMs, about)) return
        UnlockToldRecord.clear(app)
        BootUnlockGap.say(app, SafeLine.of(WdLines.BG_NOTICE_GONE))
    }

    /** [forgetFrom] that never throws (a corrupt record, a failed commit): the failure is said with its cause and false is returned. */
    suspend fun forgetSafely(app: Context, intent: Intent?): Boolean {
        return runCatchingSuspend { forgetFrom(app, intent) }
            .onFailure { BootUnlockGap.say(app, SafeLine.of(WdLines.BG_COUNT_FAILED, Arg.code(BootUnlockGap.Skip.FAILED), Arg.failure(it))) }
            .isSuccess
    }

    /** For the Activity: a tap that arrives with this notice's boots is handled off the main thread. A relaunch from the recents list is not a tap. */
    fun noteOpened(context: Context, intent: Intent?) {
        if (intent == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        if (bootsOf(intent) == null) return
        val app = context.applicationContext
        ProcessScope.scope.launch { forgetSafely(app, intent) }
    }

    private fun bootsOf(intent: Intent?): Pair<Long, Long>? {
        if (intent == null) return null
        val (boot, about) = try {
            intent.getLongExtra(EXTRA_BOOT, 0L) to intent.getLongExtra(EXTRA_ABOUT, 0L)
        } catch (e: RuntimeException) {
            return null
        }
        return if (boot > 0L && about > 0L) boot to about else null
    }
}

/** The swipe of the missed-before-unlock notice. Not exported; only the notice's own delete intent reaches it. The record is dropped before the receiver ends. */
class MissedNoticeSwipeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val app = context.applicationContext
        ProcessScope.scope.launch {
            try {
                MissedNoticeSeen.forgetSafely(app, intent)
            } finally {
                pending?.finish()
            }
        }
    }
}
