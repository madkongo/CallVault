/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.playback

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.baba.callvault.R
import com.baba.callvault.services.playback.PlaybackSession.StopReason
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.ui.viewmodels.RecordingPlaybackController.Phase
import com.baba.callvault.utils.PlaybackLog
import com.baba.callvault.utils.PlaybackOp
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * The foreground service behind the playback notice (GitHub #96, BabApps #536). Type mediaPlayback, id 4755. It shares its
 * process with the keep-alive and the recorder, so nothing in it may throw out of a callback or leave a start without a
 * startForeground (design H2):
 *
 *  - [onStartCommand] runs startForeground FIRST, in every case, from memory only; only then does it read the playback and,
 *    if there is nothing to play, run the stop sequence. A stop that arrives before the first start does nothing: the start acts
 *    on the session's state as it is THEN, so a stop followed by a new play is not undone.
 *  - every platform call is wrapped, and a failure is one always-on line (PLAYBACK_NOTICE_CALL_FAILED).
 *
 * It never touches the microphone, a call's audio or notification 4720.
 */
class PlaybackNoticeService : Service(), PlaybackSession.Host {

    companion object {
        /**
         * A paused session with CallVault off screen ends after this long (device test 12.1.3). Android 13-16 SystemUI gives
         * the app no callback when the paused media card is swiped away (MediaDataFilterImpl.onSwipeToDismiss only marks it
         * timed out), and OxygenOS 14 draws no Stop at all. 10 minutes is SystemUI's own PAUSED_MEDIA_TIMEOUT: after it the
         * system hides a paused card by itself, so a session older than that is one nobody can see or stop, while a shorter
         * limit would end a pause the user can still see and resume.
         */
        const val PAUSED_UNSEEN_END_MS = 10 * 60_000L
    }

    private data class NoticeKey(
        val phase: Phase,
        val uri: android.net.Uri?,
        val speed: Float,
        val seekEpoch: Int,
        val blockedByCall: Boolean,
        val durationMs: Int,
        val ui: PlaybackSession.SessionUi,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observing: Job? = null
    private var pausedUnseen: Job? = null
    private var mediaSession: MediaSession? = null
    private var screenReceiver: BroadcastReceiver? = null
    private var unlockReceiver: BroadcastReceiver? = null

    /** True once the first onStartCommand ran startForeground. Before it, a stop does nothing (stopSelf first would crash the process). */
    private var foregroundCalled = false
    private var inForeground = false
    private var ended = false
    private var taskRemoved = false
    private var postedLogged = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        PlaybackLog.ran(this, PlaybackOp.SESSION) {
            PlaybackSession.init(this)
            PlaybackSession.attachHost(this)
        }
        PlaybackLog.ran(this, PlaybackOp.CHANNEL) { PlaybackNotice.ensureChannel(LocalizedContext.of(this)) }
        createSession()
        registerScreenReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // H2: startForeground comes first, always, built from memory (no IO), whatever the state is.
        enterForeground()
        foregroundCalled = true
        PlaybackLog.ran(this, PlaybackOp.SESSION) { afterForeground() }
        return START_NOT_STICKY
    }

    private fun afterForeground() {
        when (PlaybackSession.controller.state.value.phase) {
            Phase.IDLE -> PlaybackSession.stop(StopReason.BEFORE_START)
            // An open failure ends the notice only: the controller stays in ERROR for the Repair card, the row text and a retry.
            Phase.ERROR -> PlaybackSession.endNotice(StopReason.ERROR)
            else -> {
                ended = false
                startObserving()
                refuseWhenNotForeground()
            }
        }
    }

    private fun startObserving() {
        if (observing?.isActive == true) return
        observing = scope.launch {
            combine(PlaybackSession.controller.state, PlaybackSession.ui) { s, u ->
                NoticeKey(s.phase, s.activeUri, s.speed, s.seekEpoch, s.blockedByCall, s.durationMs, u)
            }.distinctUntilChanged().collect { render() }
        }
    }

    /** Draws the current state. Never throws. */
    private fun render() {
        // A state change that was already on its way when the service ended must not draw the notice back.
        if (ended) return
        PlaybackLog.ran(this, PlaybackOp.SESSION) {
            when (PlaybackSession.controller.state.value.phase) {
                Phase.IDLE -> PlaybackSession.stop(StopReason.USER)
                Phase.ERROR -> PlaybackSession.endNotice(StopReason.ERROR)
                Phase.LOADING, Phase.PLAYING -> {
                    enterForeground()
                    if (!refuseWhenNotForeground()) updateSession()
                }
                Phase.PAUSED -> { leaveForeground(); updateSession() }
            }
            armPausedUnseen()
        }
    }

    /**
     * Runs the paused timer while the session is paused, CallVault is off screen and no call is being waited for; cancels it
     * otherwise. A re-render with the same facts keeps the running timer (it counts from the moment they became true).
     */
    private fun armPausedUnseen() {
        val state = PlaybackSession.controller.state.value
        val unseen = !ended && state.phase == Phase.PAUSED && !state.blockedByCall && !PlaybackSession.ui.value.visible
        if (!unseen) {
            pausedUnseen?.cancel()
            pausedUnseen = null
            return
        }
        if (pausedUnseen?.isActive == true) return
        pausedUnseen = scope.launch {
            kotlinx.coroutines.delay(PAUSED_UNSEEN_END_MS)
            PlaybackLog.ran(this@PlaybackNoticeService, PlaybackOp.SESSION) { PlaybackSession.pausedUnseenTooLong() }
        }
    }

    /**
     * Android refused startForeground while audio is on (Android 12+, from the background): audio never goes on without the
     * foreground state. True when it was refused and playback was paused and the notice removed.
     */
    private fun refuseWhenNotForeground(): Boolean {
        if (inForeground || ended) return false
        val phase = PlaybackSession.controller.state.value.phase
        if (phase != Phase.PLAYING && phase != Phase.LOADING) return false
        PlaybackSession.foregroundRefused(PlaybackSession.Source.MEDIA_SESSION)
        return true
    }

    // ---- the notice ----

    private data class Snapshot(val state: com.baba.callvault.ui.viewmodels.RecordingPlaybackController.PlaybackState, val content: PlaybackNoticeContent.Content, val label: String?)

    private fun snapshot(): Snapshot {
        val state = PlaybackSession.controller.state.value
        val ui = PlaybackSession.ui.value
        val lockOn = PlaybackSession.isLockOn(this)
        // A screen that is off counts as locked (a delayed lock has not engaged yet), and so does anything unreadable: the name stays out.
        val interactive = PlaybackLog.guard(this, PlaybackOp.SESSION) { getSystemService(PowerManager::class.java).isInteractive }
        val locked = PlaybackLog.guard(this, PlaybackOp.SESSION) { getSystemService(KeyguardManager::class.java).isKeyguardLocked }
        val keyguard = PlaybackNoticeContent.hiddenFromLockScreen(interactive, locked)
        val content = PlaybackNoticeContent.of(
            appLockOn = lockOn,
            keyguardLocked = keyguard,
            appUsable = PlaybackSession.isAppUsable(this),
            phase = state.phase,
            blockedByCall = state.blockedByCall,
            label = ui.label,
            modeListenerAvailable = AndroidCallAudioGate(this).canListen,
        )
        return Snapshot(state, content, ui.label)
    }

    private fun buildNotice(ongoing: Boolean): Notification {
        val ctx = LocalizedContext.of(this)
        return try {
            val snap = snapshot()
            PlaybackNotice.build(
                ctx, mediaSession?.sessionToken,
                PlaybackNotice.View(snap.content, snap.label, PlaybackSession.playingRecordingName(), ongoing),
            )
        } catch (e: Exception) {
            PlaybackLog.callFailed(this, PlaybackOp.NOTIFY, e)
            PlaybackNotice.fallback(ctx)
        }
    }

    /** The platform call, a seam so a test can make Android refuse it. */
    @androidx.annotation.VisibleForTesting
    internal var foregroundCall: (Int, Notification, Int) -> Unit = { id, notice, type -> startForeground(id, notice, type) }

    /** startForeground for the playing state. True when Android took it. */
    private fun enterForeground(): Boolean {
        val ok = PlaybackLog.ran(this, PlaybackOp.START_FOREGROUND) {
            foregroundCall(PlaybackNotice.ID, buildNotice(ongoing = true), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        }
        inForeground = inForeground || ok
        if (ok) noteFirstPost()
        return ok
    }

    /** Paused: leave the foreground but keep the notice, posted again as not ongoing so it can be swiped (M2). */
    private fun leaveForeground() {
        if (inForeground) {
            PlaybackLog.ran(this, PlaybackOp.STOP_FOREGROUND) { stopForeground(STOP_FOREGROUND_DETACH) }
            inForeground = false
        }
        PlaybackLog.ran(this, PlaybackOp.NOTIFY) {
            getSystemService(NotificationManager::class.java).notify(PlaybackNotice.ID, buildNotice(ongoing = false))
        }
    }

    private fun noteFirstPost() {
        if (postedLogged) return
        postedLogged = true
        PlaybackLog.ran(this, PlaybackOp.NOTIFY) {
            val manager = getSystemService(NotificationManager::class.java)
            val channelOff = manager.getNotificationChannel(PlaybackNotice.CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE
            PlaybackLog.record(this, SafeLine.of(UiLines.PLAYBACK_NOTICE_POSTED, Arg.flag(manager.areNotificationsEnabled()), Arg.flag(channelOff)))
        }
    }

    // ---- the media session (headset buttons, media controls, Stop on Android 13+) ----

    /** What the headset, the media controls and the Stop custom action call. Every one goes to the one command entry. */
    @androidx.annotation.VisibleForTesting
    internal val sessionCallback = object : MediaSession.Callback() {
        override fun onPlay() = fromSession { PlaybackSession.command(PlaybackSession.Command.PLAY, PlaybackSession.Source.MEDIA_SESSION) }
        override fun onPause() = fromSession { PlaybackSession.command(PlaybackSession.Command.PAUSE, PlaybackSession.Source.MEDIA_SESSION) }
        override fun onStop() = fromSession { PlaybackSession.command(PlaybackSession.Command.STOP, PlaybackSession.Source.MEDIA_SESSION) }
        override fun onSeekTo(pos: Long) = fromSession { PlaybackSession.controller.seekTo(pos.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()) }
        override fun onCustomAction(action: String, extras: Bundle?) = fromSession {
            if (action == PlaybackNotice.CUSTOM_STOP) PlaybackSession.command(PlaybackSession.Command.STOP, PlaybackSession.Source.MEDIA_SESSION)
        }
    }

    /** The state last given to the session, so a test can read what the media controls would draw. */
    @androidx.annotation.VisibleForTesting
    internal var lastPlaybackState: PlaybackState? = null

    private fun createSession() {
        PlaybackLog.ran(this, PlaybackOp.SESSION) {
            val session = MediaSession(this, "CallVaultPlayback")
            session.setCallback(sessionCallback, Handler(Looper.getMainLooper()))
            mediaSession = session
        }
    }

    private fun fromSession(block: () -> Unit) {
        PlaybackLog.ran(this, PlaybackOp.SESSION, block)
    }

    private fun updateSession() {
        PlaybackLog.ran(this, PlaybackOp.SESSION) {
            val ctx = LocalizedContext.of(this)
            val snap = snapshot()
            val playing = snap.state.phase == Phase.PLAYING
            val code = when (snap.state.phase) {
                Phase.LOADING -> PlaybackState.STATE_BUFFERING
                Phase.PLAYING -> PlaybackState.STATE_PLAYING
                else -> PlaybackState.STATE_PAUSED
            }
            // Device test 12.1.10: PLAY_PAUSE alone drew a Play button that was then refused.
            val actions = PlaybackNoticeContent.sessionActions(active = playing || snap.state.phase == Phase.LOADING, offersPlay = snap.content.offersPlay)
            val position = (PlaybackSession.controller.livePositionMs() ?: snap.state.positionMs).toLong()
            val state = PlaybackState.Builder()
                .setActions(actions)
                // Always present while the session lives: on Android 13+ this is the only Stop the media controls can draw.
                .addCustomAction(PlaybackState.CustomAction.Builder(PlaybackNotice.CUSTOM_STOP, ctx.getString(R.string.home_player_stop), R.drawable.ic_stop).build())
                .setState(code, position, if (playing) snap.state.speed else 0f, android.os.SystemClock.elapsedRealtime())
                .build()
            lastPlaybackState = state
            val session = mediaSession ?: return@ran
            val title = PlaybackNotice.titleOf(ctx, snap.content, snap.label)
            session.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, snap.state.durationMs.toLong())
                    .build(),
            )
            session.setPlaybackState(state)
            session.setSessionActivity(PlaybackNotice.openIntent(ctx, PlaybackSession.playingRecordingName()))
            session.isActive = true
        }
    }

    // ---- the screen (the lock screen must never show the name) ----

    private fun registerScreenReceiver() {
        PlaybackLog.ran(this, PlaybackOp.RECEIVER_REGISTER) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) { PlaybackSession.republish() }
            }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            screenReceiver = receiver
        }
        PlaybackLog.ran(this, PlaybackOp.RECEIVER_REGISTER) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) { PlaybackSession.republish() }
            }
            // The unlock brings Play back. Android 14+ sends USER_PRESENT from SystemUI's own uid, so a RECEIVER_NOT_EXPORTED
            // receiver never gets it (cv-a16 broadcast history, 2026-12-09). It is a protected broadcast (only the system and
            // SystemUI can send it) and the receiver only re-reads the live state, so no export flag is needed: the same form
            // as LockedActionSettle.
            registerReceiver(receiver, IntentFilter(Intent.ACTION_USER_PRESENT))
            unlockReceiver = receiver
        }
    }

    // ---- the end ----

    override fun promote(): Boolean = enterForeground()

    override fun demote() {
        if (!foregroundCalled || ended) return
        PlaybackLog.ran(this, PlaybackOp.SESSION) {
            leaveForeground()
            updateSession()
            armPausedUnseen()
        }
    }

    override fun end(reason: StopReason) {
        // H2: before the first startForeground nothing ends. stopSelf now would crash the process; the first start reads the state.
        if (!foregroundCalled) return
        finish()
    }

    /** The stop sequence. Idempotent: Stop, a swipe, the task and the system can arrive together. */
    private fun finish() {
        if (ended) return
        ended = true
        observing?.cancel()
        pausedUnseen?.cancel()
        PlaybackLog.ran(this, PlaybackOp.STOP_FOREGROUND) { stopForeground(STOP_FOREGROUND_REMOVE) }
        inForeground = false
        // A paused notice is detached, so stopForeground no longer removes it: always cancel (M2).
        PlaybackLog.ran(this, PlaybackOp.CANCEL) { getSystemService(NotificationManager::class.java).cancel(PlaybackNotice.ID) }
        releaseSession()
        unregisterScreenReceiver()
        PlaybackSession.detachHost(this)
        PlaybackLog.ran(this, PlaybackOp.STOP_SELF) { stopSelf() }
    }

    private fun releaseSession() {
        val session = mediaSession ?: return
        mediaSession = null
        PlaybackLog.ran(this, PlaybackOp.SESSION_RELEASE) {
            session.isActive = false
            session.release()
        }
    }

    private fun unregisterScreenReceiver() {
        listOfNotNull(screenReceiver, unlockReceiver).forEach { receiver ->
            PlaybackLog.ran(this, PlaybackOp.RECEIVER_UNREGISTER) { unregisterReceiver(receiver) }
        }
        screenReceiver = null
        unlockReceiver = null
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        taskRemoved = true
        PlaybackLog.ran(this, PlaybackOp.SESSION) { PlaybackSession.stop(StopReason.TASK_REMOVED) }
    }

    override fun onDestroy() {
        // The system can stop a detached, paused service on its own (design F21): playback ends with it, nothing stays behind.
        PlaybackLog.ran(this, PlaybackOp.SESSION) {
            observing?.cancel()
            PlaybackSession.detachHost(this)
            if (!ended && !taskRemoved) PlaybackSession.stop(StopReason.SERVICE_DESTROYED)
        }
        ended = true
        PlaybackLog.ran(this, PlaybackOp.CANCEL) { getSystemService(NotificationManager::class.java).cancel(PlaybackNotice.ID) }
        releaseSession()
        unregisterScreenReceiver()
        scope.cancel()
        super.onDestroy()
    }
}
