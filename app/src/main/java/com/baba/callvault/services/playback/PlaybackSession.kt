/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.playback

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import com.baba.callvault.data.merge.PlaybackStopHook
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.RecordingCopies
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.system.AppLock
import com.baba.callvault.ui.viewmodels.RecordingPlaybackController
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The one player of the process (GitHub #96, BabApps #536). It used to belong to the home screen's ViewModel, so pressing Home
 * left audio playing with nothing to stop it. Now the process owns it, a small foreground service shows the notice, and every
 * way playback can end goes through [stop]. Main thread only, except [onCopies] being called from a flow the session collects on Main.
 *
 * Nothing here touches the microphone, a call's audio, the recorder or notification 4720.
 */
object PlaybackSession {

    enum class Command { PLAY, PAUSE, STOP }

    /** Who asked, for the log and for what a source is allowed to do. */
    enum class Source { APP, NOTIFICATION, MEDIA_SESSION }

    enum class StopReason { USER, SWIPE, TASK_REMOVED, RECORDING_GONE, SERVICE_DESTROYED, CONSUMED_BY_MERGE, ERROR, BEFORE_START, PLAY_REFUSED, PAUSED_UNSEEN }

    /** What the notice needs that is not in the controller: where the app is, and the contact label. */
    data class SessionUi(val visible: Boolean = false, val unlocked: Boolean = false, val label: String? = null, val tick: Int = 0)

    /** The service, as the session sees it. Registered in the service's onCreate, removed in onDestroy. */
    interface Host {
        /** Puts the service in the foreground (startForeground). False when Android refused. */
        fun promote(): Boolean

        /**
         * The stop sequence. Idempotent. Before the service's first onStartCommand it does nothing: the first start reads the
         * session's CURRENT state, so startForeground still comes first and a stop followed by a new play is not undone.
         */
        fun end(reason: StopReason)

        /**
         * A Play was refused (a call, no focus) after [promote]: leaves the foreground and shows the paused notice again,
         * not ongoing, so it can be swiped. The service and the media session stay (design §12.1.13).
         */
        fun demote()
    }

    /** How long a playing file may be absent from the catalog before playback stops: one rescan's worth of churn. */
    const val GONE_DEBOUNCE_MS = 1_000L

    @VisibleForTesting
    internal var scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @VisibleForTesting
    internal var startService: (Context) -> Unit = { context ->
        ContextCompat.startForegroundService(context, Intent(context, PlaybackNoticeService::class.java))
    }

    @VisibleForTesting
    internal var isLockOn: (Context) -> Boolean = { AppLock.isEnabled(it) }

    @VisibleForTesting
    internal var labelFor: (Context, String) -> String = { context, name -> RecordingsRepository.labelFor(context, name) }

    @VisibleForTesting
    internal var catalogWatch: (Context) -> kotlinx.coroutines.flow.Flow<List<RecordingCopies>> =
        { RecordingDatabase.get(it).recordingDao().observeCopies() }

    private var appContext: Context? = null
    private var controllerField: RecordingPlaybackController? = null
    private var host: Host? = null
    private var mergeHookSet = false
    private var watching = false
    private var seenInCatalog = false
    private var goneJob: Job? = null
    private var noticeUnavailable = false

    /** The playing recording's name, when known (a copy row played by address is looked up in [knownUris]). */
    private var playingName: String? = null

    private var knownUris: Map<String, String> = emptyMap()
    private var driveUris: Set<String> = emptySet()

    private val _ui = MutableStateFlow(SessionUi())
    val ui: StateFlow<SessionUi> = _ui.asStateFlow()

    val controller: RecordingPlaybackController
        @Synchronized get() = controllerField ?: RecordingPlaybackController(
            scope = scope,
            isDriveUri = { uri -> uri.toString() in driveUris },
        ).also { controllerField = it }

    fun isIdle(): Boolean = controllerField?.state?.value?.phase.let { it == null || it == Phase.IDLE }

    /** Remembers the application context and registers the merge hook. No I/O. Safe to call again. */
    fun init(context: Context) {
        val app = context.applicationContext
        if (appContext == null) appContext = app
        if (!mergeHookSet) {
            mergeHookSet = true
            PlaybackStopHook.listener = PlaybackStopHook.Listener { ctx, names -> stopForMerge(ctx, names) }
        }
    }

    fun attachHost(h: Host) { host = h }

    fun detachHost(h: Host) { if (host === h) host = null }

    // ---- the app's own taps ----

    /** Plays [uri] from the app. [displayName] is the recording's name when the caller has it. */
    fun play(context: Context, displayName: String?, uri: Uri, startAtMs: Int = 0) {
        init(context)
        val ctx = appContext ?: context.applicationContext
        val name = displayName ?: knownUris[uri.toString()]
        playingName = name
        seenInCatalog = uri.toString() in knownUris
        goneJob?.cancel()
        noticeUnavailable = false
        _ui.update { it.copy(label = null) }
        startWatching(ctx)
        // Started while the app is on screen: that is what lets Android 17 keep the audio going in the background.
        noticeUnavailable = !startNotice(ctx)
        controller.play(ctx, uri, startAtMs, name)
        name?.let { resolveLabel(ctx, it) }
    }

    /** A recording's volume while the slider moves: heard at once when it is the loaded one, not saved (BabApps #689). */
    fun previewLevel(name: String, level: PlaybackLevel) = controller.setLevel(name, level)

    /** A recording's volume the user settled on: heard at once when loaded, and kept for that recording. */
    fun saveLevel(context: Context, name: String, level: PlaybackLevel) {
        controller.setLevel(name, level, settled = true)
        PlaybackLevels.set(context, name, level)
    }

    /** The app's Play from a paused track. The service is detached then, so it is brought back to the foreground first. */
    fun resume(context: Context) {
        init(context)
        val ctx = appContext ?: context.applicationContext
        val phase = controller.state.value.phase
        if (phase == Phase.PAUSED) ensureForeground(ctx)
        // A retry from ERROR loads again, and the notice ended with the failure: it comes back with the new load.
        if (phase == Phase.ERROR) noticeUnavailable = !startNotice(ctx)
        controller.resume()
        if (phase == Phase.PAUSED) demoteIfRefused()
    }

    /**
     * After a Play that was promoted first: if it did not start (a call, no focus), the service goes back to the paused notice.
     * Ending the service here took the notice and the session away during a call (device test 12.1.13).
     */
    private fun demoteIfRefused() {
        val after = controller.state.value.phase
        if (after != Phase.PLAYING && after != Phase.LOADING) host?.demote()
    }

    fun pause() = controller.pause()

    /** The mode may have changed while no listener was running (Android 11). */
    fun refreshCallGate() = controller.recheckCallGate()

    // ---- the app's place on screen ----

    /**
     * [visible]: CallVault has an activity on screen. [unlocked]: with the app lock on, the user has authenticated.
     * With the lock on, Play is offered outside the app only while both are true.
     */
    fun setAppState(visible: Boolean, unlocked: Boolean) {
        _ui.update { it.copy(visible = visible, unlocked = unlocked) }
        // The notice could not be started and the app left the screen: Android 17 would mute it, and a private call
        // must not play on with nothing to stop it.
        if (!visible && noticeUnavailable && controllerField?.state?.value?.phase == Phase.PLAYING) controller.pause()
    }

    /** The app lock was switched, or the keyguard changed: the notice is built again from the new facts. */
    fun republish() { _ui.update { it.copy(tick = it.tick + 1) } }

    fun isAppUsable(context: Context): Boolean {
        val s = _ui.value
        return s.visible && (!isLockOn(context) || s.unlocked)
    }

    // ---- commands from the notice, the media controls and the headset ----

    fun command(command: Command, source: Source) {
        val ctx = appContext ?: return
        when (command) {
            Command.PAUSE -> controller.pause()
            Command.STOP -> stop(if (source == Source.NOTIFICATION) StopReason.SWIPE else StopReason.USER)
            Command.PLAY -> playFromOutside(ctx, source)
        }
    }

    private fun playFromOutside(ctx: Context, source: Source) {
        val phase = controller.state.value.phase
        if (phase == Phase.IDLE || phase == Phase.ERROR) return
        // With the app lock on, audio never starts from outside the app (design M4, review R2-L1).
        if (isLockOn(ctx) && !isAppUsable(ctx)) {
            PlaybackLog.record(ctx, SafeLine.of(UiLines.PLAYBACK_REFUSED_LOCKED, Arg.code(source)))
            return
        }
        // Security review 2.5.2, N1: with the app lock off too, a locked phone never starts a call's audio (the lock-screen media
        // controls, a headset button, the notice). Unreadable counts as locked. Pause and Stop are not refused.
        if (isKeyguardLocked(ctx)) {
            PlaybackLog.record(ctx, SafeLine.of(UiLines.PLAYBACK_REFUSED_KEYGUARD, Arg.code(source)))
            return
        }
        controller.recheckCallGate()
        // The service goes to the foreground first, then focus is asked for (Android 15+ gives focus only to such an app).
        if (!ensureForeground(ctx)) {
            PlaybackLog.record(ctx, SafeLine.of(UiLines.PLAYBACK_NOTICE_BG_START_REFUSED, Arg.code(source)))
            return
        }
        controller.resume()
        // Still not playing (a call, no focus): a service left in the foreground would be a notice that cannot be swiped away,
        // so it goes back to the paused notice. The "waits for the call" line stays and Play returns when the call ends.
        demoteIfRefused()
    }

    private fun isKeyguardLocked(ctx: Context): Boolean =
        runCatching { ctx.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked }.getOrNull() != false

    private fun ensureForeground(ctx: Context): Boolean = host?.promote() ?: startNotice(ctx)

    private fun startNotice(ctx: Context): Boolean {
        val ok = try {
            startService(ctx)
            true
        } catch (e: Exception) {
            PlaybackLog.record(ctx, SafeLine.of(UiLines.PLAYBACK_NOTICE_START_FAILED, Arg.cls(e)))
            false
        }
        return ok
    }

    // ---- every way playback ends ----

    /** Stops playback and removes the notice. Idempotent: Stop, a swipe, the task and the system may all arrive together. */
    fun stop(reason: StopReason) {
        val ctx = appContext
        val wasActive = controllerField?.state?.value?.phase.let { it != null && it != Phase.IDLE } || host != null
        playingName = null
        goneJob?.cancel()
        // The service first: it stops watching the controller, so the controller's own idle state does not come back as a second stop.
        val h = host
        if (h != null) h.end(reason) else if (wasActive && ctx != null) cancelNotice(ctx)
        controllerField?.stop()
        if (wasActive && ctx != null) PlaybackLog.record(ctx, SafeLine.of(UiLines.PLAYBACK_NOTICE_ENDED, Arg.code(reason)))
    }

    /**
     * Ends the service and the notice and leaves the controller as it is. An open failure ends here: the controller stays in
     * ERROR, so the Repair card, the row's error line, the missing-file prune and a retry from ERROR still work (review R2-H1).
     */
    fun endNotice(reason: StopReason, keepName: Boolean = false) {
        val ctx = appContext
        val h = host
        if (!keepName) playingName = null
        if (h != null) h.end(reason) else if (ctx != null) cancelNotice(ctx)
        if (ctx != null) PlaybackLog.record(ctx, SafeLine.of(UiLines.PLAYBACK_NOTICE_ENDED, Arg.code(reason)))
    }

    /**
     * Android refused startForeground to a service that is playing (Android 12+, from the background). Audio must never go
     * on without the foreground state: pause it, say so in the always-on log, and take the notice away.
     */
    fun foregroundRefused(source: Source) {
        val ctx = appContext
        if (ctx != null) PlaybackLog.record(ctx, SafeLine.of(UiLines.PLAYBACK_NOTICE_BG_START_REFUSED, Arg.code(source)))
        // Loading has nothing to pause yet, and would start by itself when prepared: it ends instead.
        if (controller.state.value.phase == Phase.LOADING) controller.stop() else controller.pause()
        noticeUnavailable = true
        val h = host
        if (h != null) h.end(StopReason.PLAY_REFUSED) else if (ctx != null) cancelNotice(ctx)
    }

    /**
     * The service's paused timer ran out: paused for [PlaybackNoticeService.PAUSED_UNSEEN_END_MS] with CallVault off screen and
     * no call to wait for. Android 13+ gives the app no callback when the paused media card is swiped away (SystemUI only marks
     * it timed out), so this is what ends a session nobody can see. Re-checked here, so a late timer never ends a live one.
     */
    fun pausedUnseenTooLong() {
        val ctx = appContext ?: return
        val s = controllerField?.state?.value ?: return
        if (s.phase != Phase.PAUSED || s.blockedByCall || _ui.value.visible) return
        PlaybackLog.record(ctx, SafeLine.of(UiLines.PLAYBACK_STOPPED_PAUSED_UNSEEN, Arg.count((PlaybackNoticeService.PAUSED_UNSEEN_END_MS / 60_000L).toInt())))
        // Only the notice and the media session end: the player stays paused at its place, so the app's own player still
        // resumes from there, and Play in the app brings the notice back (review rv-fix-96-device M1).
        endNotice(StopReason.PAUSED_UNSEEN, keepName = true)
    }

    /** Removes a notice a dead process left (design F8). Logged only when one was really there. */
    fun clearStaleNotice(context: Context) {
        val manager = PlaybackLog.guard(context, PlaybackOp.CANCEL) { context.getSystemService(NotificationManager::class.java) } ?: return
        val shown = PlaybackLog.guard(context, PlaybackOp.NOTIFY) { manager.activeNotifications.any { it.id == PlaybackNotice.ID } } ?: false
        PlaybackLog.guard(context, PlaybackOp.CANCEL) { manager.cancel(PlaybackNotice.ID) }
        if (shown) PlaybackLog.record(context, SafeLine.of(UiLines.PLAYBACK_NOTICE_STALE_CLEARED))
    }

    private fun cancelNotice(ctx: Context) {
        PlaybackLog.guard(ctx, PlaybackOp.CANCEL) { ctx.getSystemService(NotificationManager::class.java).cancel(PlaybackNotice.ID) }
    }

    private suspend fun stopForMerge(ctx: Context, names: Collection<String>) = withContext(Dispatchers.Main.immediate) {
        val playing = playingName ?: controllerField?.state?.value?.activeUri?.let { knownUris[it.toString()] }
        if (playing != null && playing in names) {
            PlaybackLog.record(ctx, SafeLine.of(UiLines.PLAYBACK_STOPPED_FOR_MERGE))
            stop(StopReason.CONSUMED_BY_MERGE)
        }
    }

    // ---- the playing file leaves the library ----

    private fun startWatching(ctx: Context) {
        if (watching) return
        watching = true
        scope.launch {
            try {
                catalogWatch(ctx).collect { rows -> onCopies(ctx, rows) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                watching = false
                PlaybackLog.callFailed(ctx, PlaybackOp.CATALOG_WATCH, e)
            }
        }
    }

    /**
     * The catalog's copies changed. A playing file that WAS in the catalog and is no longer, for [GONE_DEBOUNCE_MS], is gone
     * (deleted, renamed, replaced outside the app): playback stops. A file never seen in the catalog is never judged gone.
     */
    @VisibleForTesting
    internal fun onCopies(ctx: Context, rows: List<RecordingCopies>) {
        val uris = HashMap<String, String>()
        val drive = HashSet<String>()
        rows.forEach { row ->
            row.localUri?.let { uris[it] = row.displayName }
            row.driveUri?.let { uris[it] = row.displayName; drive += it }
        }
        knownUris = uris
        driveUris = drive
        val state = controllerField?.state?.value ?: return
        val active = state.activeUri ?: return
        if (state.phase == Phase.IDLE) return
        if (active.toString() in uris) {
            seenInCatalog = true
            goneJob?.cancel()
            return
        }
        if (!seenInCatalog || goneJob?.isActive == true) return
        goneJob = scope.launch {
            delay(GONE_DEBOUNCE_MS)
            val now = controllerField?.state?.value
            // Still the same track and still absent: one scheduled stop never ends a recording the user started meanwhile.
            if (now?.activeUri == active && active.toString() !in knownUris) {
                PlaybackLog.record(ctx, SafeLine.of(UiLines.PLAYBACK_STOPPED_RECORDING_GONE))
                stop(StopReason.RECORDING_GONE)
            }
        }
    }

    private fun resolveLabel(ctx: Context, name: String) {
        scope.launch {
            val label = withContext(Dispatchers.IO) { PlaybackLog.guard(ctx, PlaybackOp.LABEL) { labelFor(ctx, name) } }
            if (label != null && playingName == name) _ui.update { it.copy(label = label) }
        }
    }

    /** The recording's name for the media metadata's intent, or null. */
    fun playingRecordingName(): String? = playingName

    @VisibleForTesting
    internal fun resetForTest() {
        controllerField?.release()
        controllerField = null
        host = null
        appContext = null
        mergeHookSet = false
        watching = false
        seenInCatalog = false
        goneJob?.cancel()
        goneJob = null
        noticeUnavailable = false
        playingName = null
        knownUris = emptyMap()
        driveUris = emptySet()
        _ui.value = SessionUi()
        PlaybackStopHook.listener = null
    }

    @VisibleForTesting
    internal fun installForTest(controller: RecordingPlaybackController) { controllerField = controller }
}
