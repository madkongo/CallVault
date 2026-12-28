/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.CancellationSignal
import com.baba.callvault.services.playback.AndroidCallAudioGate
import com.baba.callvault.services.playback.AndroidPlaybackEffects
import com.baba.callvault.services.playback.CallAudioGate
import com.baba.callvault.services.playback.EvenOutConfig
import com.baba.callvault.services.playback.PlaybackEffects
import com.baba.callvault.services.playback.PlaybackLevel
import com.baba.callvault.services.playback.PlaybackLevels
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines
import java.io.FileNotFoundException
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * RecordingPlaybackController owns a single [MediaPlayer] and exposes its playback state as a
 * [StateFlow] for Compose.
 *
 * It is best-effort and never crashes the UI: a SAF content URI from Google Drive may need to buffer
 * or download before it can play, so we always [MediaPlayer.prepareAsync] with a LOADING state and an
 * [MediaPlayer.OnErrorListener] that surfaces a brief error instead of throwing.
 *
 * The recording is opened on an IO thread, never the main thread (G11-C §4.3, N2-145): a Drive copy's provider can take minutes to answer,
 * and `MediaPlayer.setDataSource(Context, Uri)` made that wait on the click's own thread. A separate watchdog gives the open
 * [OPEN_DEADLINE_MS] and then cancels the provider and shows ERROR, because a coroutine timeout cannot interrupt a blocking provider call.
 *
 * The caller (HomeViewModel) must call [release] in `onCleared`.
 *
 * @param scope where the open, its watchdog and the player's setup run (HomeViewModel's `viewModelScope`, so the main thread).
 */
class RecordingPlaybackController(
    private val scope: CoroutineScope,
    private val opener: DescriptorOpener = DescriptorOpener { context, uri, signal -> context.contentResolver.openAssetFileDescriptor(uri, "r", signal) },
    private val binder: SourceBinder = SourceBinder { player, afd -> PlaybackSource.bind(player, afd) },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val openDeadlineMs: Long = OPEN_DEADLINE_MS,
    /** Whether [Uri] is a copy in the Drive folder; only asked when an open timed out, for the one log line. */
    private val isDriveUri: (Uri) -> Boolean = { false },
    private val note: (Context, SafeLine) -> Unit = { context, line -> CallEndLog.record(context, line) },
    private val focusFor: (Context) -> PlaybackFocus = { AndroidPlaybackFocus(it) },
    private val noisyFor: (Context) -> NoisyWatcher = { AndroidNoisyWatcher(it) },
    /** The audio-mode check that keeps a recording from playing into a call (GitHub #96, BabApps #536). */
    private val callGateFor: (Context) -> CallAudioGate = { AndroidCallAudioGate(it) },
    /** The sound effects of one player's session, for its recording's volume (BabApps #689). */
    private val effectsFor: (sessionId: Int) -> PlaybackEffects = { AndroidPlaybackEffects(it) },
    /** The level saved for a recording; read on [ioDispatcher] beside the open. */
    private val levelFor: (Context, String?) -> PlaybackLevel = { context, name -> PlaybackLevels.get(context, name) },
) {

    /** Opens a recording's bytes; may block for as long as its provider does. A seam for tests. */
    fun interface DescriptorOpener {
        fun open(context: Context, uri: Uri, signal: CancellationSignal): AssetFileDescriptor?
    }

    /** Hands an opened descriptor to a player. A seam for tests; [PlaybackSource.bind] in the app. */
    fun interface SourceBinder {
        fun bind(player: MediaPlayer, afd: AssetFileDescriptor)
    }

    companion object {
        private const val TAG = "CV:PlaybackController"

        /**
         * How long an open may take: about 20 MB for a 45-minute Opus call over 2 Mbit/s is ~80 s (📐), so 120 s. The user can leave at
         * any time, which cancels the open.
         */
        const val OPEN_DEADLINE_MS = 120_000L
        /** The player volume is logged in thousandths (250 = a quarter). */
        private const val PER_MILLE = 1000f
    }

    /** Coarse playback phase for the active track. */
    enum class Phase { IDLE, LOADING, PLAYING, PAUSED, ERROR }

    /** Why the recording's volume setting is not heard: the phone could not apply it, or another app controls the effect. */
    enum class EffectTrouble { UNAVAILABLE, NOT_IN_CONTROL }

    /**
     * Snapshot of playback state for the UI.
     *
     * @param activeUri    The URI currently loaded, or null when idle.
     * @param phase        The coarse playback phase.
     * @param positionMs   Current playback position in millis (0 unless playing/paused).
     * @param durationMs   Track duration in millis (0 until prepared / unknown).
     * @param speed        Playback rate; 1f is normal. Survives a seek, not a new track.
     * @param blockedByCall True when playing was refused or paused because the phone's audio mode says a call is on.
     * @param seekEpoch    Counts seeks, so the playback notice can republish on a seek and not on every position tick.
     * @param effectTrouble Set when this track's volume setting could not be applied (BabApps #689); null when it is.
     */
    data class PlaybackState(
        val activeUri: Uri? = null,
        val phase: Phase = Phase.IDLE,
        val positionMs: Int = 0,
        val durationMs: Int = 0,
        val speed: Float = 1f,
        val blockedByCall: Boolean = false,
        val seekEpoch: Int = 0,
        val effectTrouble: EffectTrouble? = null,
    )

    private val _state = MutableStateFlow(PlaybackState())

    /** Observable playback state for the active track. */
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private var player: MediaPlayer? = null

    /** Kept so a Play tap in [Phase.ERROR] can load the same track again (review C154). */
    private var appContext: Context? = null

    /** Counts opens; an open's result counts only while it is still the newest ([play], [stop] and [release] move it on). Main thread only. */
    private var generation = 0L
    private var openSignal: CancellationSignal? = null
    private var watchdog: Job? = null

    private var focus: PlaybackFocus? = null
    private var noisyWatcher: NoisyWatcher? = null
    private var callGate: CallAudioGate? = null
    private var modeListener: AutoCloseable? = null

    /** A seek asked for while [Phase.LOADING]: applied in the prepared callback, never on an unprepared player. */
    private var pendingSeekMs: Int? = null

    /** The loaded recording's name and volume; a level set by the user before the saved one was read wins ([levelTouched]). */
    private var levelKey: String? = null
    private var level: PlaybackLevel = PlaybackLevel.NORMAL
    private var levelTouched = false
    private var effects: PlaybackEffects? = null
    private val reportedProblems = HashSet<PlaybackEffects.EffectProblem>()
    /** The effects of this player could not be made at all: not tried again until the next player (#689 D6). */
    private var effectsUnmade: PlaybackEffects.EffectProblem? = null

    /**
     * Starts (or restarts) playback of [uri]. Releases any previously playing track first, then
     * prepares asynchronously and auto-starts on completion. Errors transition to [Phase.ERROR].
     *
     * @param context Application context used to open the SAF content URI.
     * @param uri     The recording's content URI.
     * @param levelKey The recording's name, whose saved volume it plays at (normal when null). Not carried to the next track.
     */
    fun play(context: Context, uri: Uri, startAtMs: Int = 0, levelKey: String? = null) {
        val appCtx = context.applicationContext
        cancelOpen()
        releasePlayer()
        appContext = appCtx
        pendingSeekMs = null
        this.levelKey = levelKey
        level = PlaybackLevel.NORMAL
        levelTouched = false
        _state.update { PlaybackState(activeUri = uri, phase = Phase.LOADING, speed = it.speed) }

        val mine = ++generation
        val signal = CancellationSignal()
        openSignal = signal
        // The deadline is its own job: it cancels the provider through the signal and shows ERROR whether or not the open ever returns.
        watchdog = scope.launch {
            delay(openDeadlineMs)
            if (mine != generation) return@launch
            generation++
            signal.cancel()
            publishFailure(uri)
            val drive = try {
                isDriveUri(uri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            note(appCtx, SafeLine.of(UiLines.PLAYBACK_OPEN_TIMED_OUT, Arg.flag(drive)))
        }
        scope.launch {
            var saved = PlaybackLevel.NORMAL
            val afd = try {
                withContext(ioDispatcher) {
                    // Not a suspend call: a failure is the store's own (it logs and answers normal); this is a last guard.
                    saved = try { levelFor(appCtx, levelKey) } catch (e: RuntimeException) { PlaybackLevel.NORMAL }
                    opener.open(appCtx, uri, signal) ?: throw FileNotFoundException()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // After a stop, a newer play or the deadline the provider's own cancel lands here as OperationCanceledException: nothing to say.
                if (mine == generation) {
                    generation++
                    watchdog?.cancel()
                    publishFailure(uri)
                    note(appCtx, SafeLine.of(UiLines.PLAYBACK_OPEN_FAILED, Arg.cls(e)))
                }
                return@launch
            }
            // Superseded, stopped or timed out while it was opening: the descriptor arrived too late, so it is closed at once.
            if (mine != generation) {
                closeQuietly(afd)
                return@launch
            }
            watchdog?.cancel()
            if (!levelTouched) level = saved
            startPlayer(uri, startAtMs, afd)
        }
    }

    /** Sets up and prepares the player over [afd] (on the main thread), then closes it: MediaPlayer dups what it needs. */
    private fun startPlayer(uri: Uri, startAtMs: Int, afd: AssetFileDescriptor) {
        runCatching {
            MediaPlayer().apply {
                // Held from the start, so a failure below releases it (the failure handler releases [player]).
                player = this
                setAudioAttributes(PLAYBACK_AUDIO_ATTRIBUTES)
                binder.bind(this, afd)
                // The applied line only for a recording with its own level: at normal nothing is logged, as before (#689).
                applyEffects(settled = !level.isNormal)
                setOnPreparedListener { mp ->
                    val duration = mp.duration.coerceAtLeast(0)
                    // Seek here rather than at the call site: until this callback runs the duration
                    // is unknown, and seekTo clamps against it — so an earlier seek would silently
                    // land at zero instead of at the moment the user asked for.
                    val start = (pendingSeekMs ?: startAtMs).coerceIn(0, duration)
                    pendingSeekMs = null
                    if (start > 0) mp.seekTo(start)
                    if (!callAllowed()) {
                        // The phone's audio mode says a call is on: never play into it. Prepared and paused, and the user is told.
                        _state.update { it.copy(phase = Phase.PAUSED, positionMs = start, durationMs = duration, blockedByCall = true) }
                        return@setOnPreparedListener
                    }
                    if (!acquireFocus()) {
                        // A call or another app holds the audio: stay prepared and paused, the user can resume (GitHub #96).
                        _state.update { it.copy(phase = Phase.PAUSED, positionMs = start, durationMs = duration) }
                        return@setOnPreparedListener
                    }
                    _state.update {
                        it.copy(phase = Phase.PLAYING, positionMs = start, durationMs = duration, blockedByCall = false)
                    }
                    mp.start()
                    applySpeed(_state.value.speed)
                }
                setOnCompletionListener {
                    giveUpAudio()
                    _state.update { it.copy(phase = Phase.PAUSED, positionMs = it.durationMs) }
                }
                setOnErrorListener { _, what, extra ->
                    AppLogger.w(TAG, "MediaPlayer error what=$what extra=$extra for $uri")
                    _state.update { it.copy(phase = Phase.ERROR) }
                    releasePlayer()
                    true // handled — prevents the default crash/reset path.
                }
                prepareAsync()
                watchMode()
            }
        }.onFailure { e ->
            AppLogger.w(TAG, "Failed to start playback for $uri: ${e.message}")
            _state.update { PlaybackState(activeUri = uri, phase = Phase.ERROR) }
            releasePlayer()
        }
        closeQuietly(afd)
    }

    private fun publishFailure(uri: Uri) {
        _state.update { PlaybackState(activeUri = uri, phase = Phase.ERROR, speed = it.speed) }
    }

    /** Supersedes any open in flight: its descriptor, if one ever arrives, is closed; the provider is asked to stop. */
    private fun cancelOpen() {
        generation++
        watchdog?.cancel()
        watchdog = null
        runCatching { openSignal?.cancel() }
        openSignal = null
    }

    private fun closeQuietly(afd: AssetFileDescriptor) {
        runCatching { afd.close() }
    }

    /** Pauses the active track if playing. */
    fun pause() {
        runCatching {
            player?.takeIf { it.isPlaying }?.let {
                it.pause()
                _state.update { s -> s.copy(phase = Phase.PAUSED, positionMs = it.currentPosition) }
            }
        }
        giveUpAudio()
    }

    /** Asks for focus and starts watching for a noisy route. False when refused (one log line); then nothing is held or watched. */
    private fun acquireFocus(): Boolean {
        val ctx = appContext ?: return false
        val granted = runCatching {
            val f = focus ?: focusFor(ctx).also { focus = it }
            f.request(::onFocusChange)
        }.getOrDefault(false)
        if (!granted) {
            note(ctx, SafeLine.of(UiLines.PLAYBACK_FOCUS_REFUSED))
            return false
        }
        runCatching {
            val w = noisyWatcher ?: noisyFor(ctx).also { noisyWatcher = it }
            w.start(::onNoisy)
        }
        return true
    }

    /** Gives focus back and stops the noisy watch. Safe to call when neither is held. */
    private fun giveUpAudio() {
        runCatching { focus?.abandon() }
        runCatching { noisyWatcher?.stop() }
    }

    private fun onFocusChange(change: Int) {
        val lost = change == AudioManager.AUDIOFOCUS_LOSS ||
            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ||
            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
        // Speech: a duck is a pause too. A gain is ignored: the user resumes (GitHub #96).
        if (!lost || _state.value.phase != Phase.PLAYING) return
        pause()
        appContext?.let { note(it, SafeLine.of(UiLines.PLAYBACK_PAUSED_FOCUS_LOST, Arg.count(change))) }
    }

    private fun onNoisy() {
        if (_state.value.phase != Phase.PLAYING) return
        pause()
        appContext?.let { note(it, SafeLine.of(UiLines.PLAYBACK_PAUSED_NOISY)) }
    }

    /**
     * Resumes a paused track. While [Phase.LOADING] it does nothing (the track starts by itself when
     * prepared; start() on a preparing player is a native error). In [Phase.ERROR] the player is gone,
     * so it loads the same track again from where it was instead of touching a null player (review C154).
     */
    fun resume() {
        val s = _state.value
        when (s.phase) {
            Phase.PLAYING, Phase.PAUSED -> runCatching {
                player?.let {
                    // Already playing: nothing to ask. Otherwise a refusal leaves it paused.
                    if (s.phase == Phase.PAUSED && !callAllowed()) {
                        _state.update { cur -> cur.copy(blockedByCall = true) }
                        return@let
                    }
                    if (s.phase == Phase.PAUSED && !acquireFocus()) return@let
                    it.start()
                    _state.update { cur -> cur.copy(phase = Phase.PLAYING, blockedByCall = false) }
                    applySpeed(_state.value.speed)
                }
            }
            Phase.ERROR -> {
                val ctx = appContext
                val uri = s.activeUri
                if (ctx != null && uri != null) {
                    AppLogger.i(TAG, "resume in ERROR: loading $uri again from ${s.positionMs} ms")
                    play(ctx, uri, s.positionMs, levelKey)
                }
            }
            Phase.LOADING, Phase.IDLE -> Unit
        }
    }

    /**
     * Seeks the active track to [positionMs] (clamped to the known duration). While [Phase.LOADING] the
     * seek is held and applied once the track is prepared; in any other unprepared phase it is ignored.
     */
    fun seekTo(positionMs: Int) {
        when (_state.value.phase) {
            Phase.LOADING -> {
                val wanted = positionMs.coerceAtLeast(0)
                pendingSeekMs = wanted
                _state.update { s -> s.copy(positionMs = wanted) }
            }
            Phase.PLAYING, Phase.PAUSED -> runCatching {
                player?.let {
                    val clamped = positionMs.coerceIn(0, _state.value.durationMs)
                    it.seekTo(clamped)
                    _state.update { s -> s.copy(positionMs = clamped, seekEpoch = s.seekEpoch + 1) }
                }
            }
            Phase.ERROR, Phase.IDLE -> Unit
        }
    }

    /** Moves [PlaybackControls.SKIP_MS] in either direction, clamped inside the recording. */
    fun skip(deltaMs: Int) {
        val state = _state.value
        // The duration is unknown until prepared, so a skip before then has nothing to be clamped against.
        if (state.phase != Phase.PLAYING && state.phase != Phase.PAUSED) return
        seekTo(PlaybackControls.skipTo(state.positionMs, deltaMs, state.durationMs))
    }

    /**
     * Advances the playback rate to the next step in the cycle.
     *
     * Applied only while actually playing: `setPlaybackParams` on a paused MediaPlayer *starts* it,
     * which would turn a speed tap into an unexpected resume. Paused, the rate is remembered and takes
     * effect on the next resume.
     */
    fun cycleSpeed() {
        val next = PlaybackControls.nextSpeed(_state.value.speed)
        _state.update { it.copy(speed = next) }
        applySpeed(next)
    }

    private fun applySpeed(speed: Float) {
        runCatching {
            player?.takeIf { it.isPlaying }?.let { it.playbackParams = it.playbackParams.setSpeed(speed) }
        }.onFailure { AppLogger.w(TAG, "Could not set playback speed to $speed: ${it.message}") }
    }

    /**
     * The volume of the recording named [key], live: applied at once when it is the loaded one, ignored otherwise (the page
     * saves it, and it applies at that recording's next play). [settled] (the user let go of the slider) writes one
     * always-on line with what was applied, so a phone's log shows whether the boost is really on. Main thread only.
     */
    fun setLevel(key: String?, newLevel: PlaybackLevel, settled: Boolean = false) {
        if (key == null || key != levelKey) return
        level = newLevel
        levelTouched = true
        applyEffects(settled)
    }

    /**
     * Puts [level] on the player: its own volume (below normal), then the session's effects (a boost above normal, even
     * out). With even out on, the player stays at full volume (silent at 0 %) and the whole level is even out's output
     * gain, so the compressor cannot undo it. When even out failed for this player, the level plays as if it were off
     * (the player's volume below normal, the boost above), so the slider still works. With no effect wanted and none made
     * yet, nothing is made: at 100 % this is today's player (#689 D5).
     */
    private fun applyEffects(settled: Boolean = false) {
        val mp = player ?: return
        val problems = if (effects == null && effectsUnmade == null && !level.needsEffects) emptyList() else effectProblems(mp)
        val evenOutFailed = effectsUnmade != null || problems.any { it.kind == PlaybackEffects.Kind.EVEN_OUT }
        val heard = if (level.evenOut && evenOutFailed) level.copy(evenOut = false) else level
        val volumeSet = applyPlayerVolume(mp, heard, settled)
        if (settled) noteLevelApplied(heard, volumeSet && problems.isEmpty())
        reportEffects(problems)
    }

    /** Sets the player's own volume to [heard]'s; false when the player refused it (one line, at [settled] only, so a drag cannot flood the log). */
    private fun applyPlayerVolume(mp: MediaPlayer, heard: PlaybackLevel, settled: Boolean): Boolean {
        val volume = heard.playerVolume
        return runCatching { mp.setVolume(volume, volume) }
            .onFailure { e -> if (settled) appContext?.let { note(it, SafeLine.of(UiLines.PLAYBACK_VOLUME_FAILED, Arg.cls(e))) } }
            .isSuccess
    }

    private fun effectProblems(mp: MediaPlayer): List<PlaybackEffects.EffectProblem> =
        // Effects that could not be made are a problem only while the level wants one (r1 L1): Reset clears the line.
        effectsUnmade?.let { if (level.needsEffects) listOf(it) else emptyList() } ?: try {
            val fx = effects ?: effectsFor(mp.audioSessionId).also { effects = it }
            fx.apply(level)
        } catch (e: RuntimeException) {
            listOf(PlaybackEffects.EffectProblem(PlaybackEffects.Kind.BOOST, e).also { effectsUnmade = it })
        }

    /** What was applied: [heard] is [level], or [level] without even out when even out failed. */
    private fun noteLevelApplied(heard: PlaybackLevel, inPlace: Boolean) {
        val ctx = appContext ?: return
        val line = SafeLine.of(
            UiLines.PLAYBACK_LEVEL_APPLIED,
            Arg.count(heard.volumePercent),
            Arg.count(heard.boostMillibels),
            Arg.count((heard.playerVolume * PER_MILLE).roundToInt()),
            Arg.flag(level.evenOut),
            Arg.dec(if (heard.evenOut) EvenOutConfig.postGainDb(heard).toDouble() else 0.0, 1),
            Arg.flag(inPlace),
        )
        note(ctx, line)
    }

    /** One always-on line per new problem of this player, and the page's line from the worst one. */
    private fun reportEffects(problems: List<PlaybackEffects.EffectProblem>) {
        val ctx = appContext
        problems.filter { reportedProblems.add(it) }.forEach { p ->
            if (ctx == null) return@forEach
            val line = p.error?.let { SafeLine.of(UiLines.PLAYBACK_EFFECT_FAILED, Arg.code(p.kind), Arg.cls(it)) }
                ?: SafeLine.of(UiLines.PLAYBACK_EFFECT_NO_CONTROL, Arg.code(p.kind))
            note(ctx, line)
        }
        val trouble = when {
            problems.any { it.error != null } -> EffectTrouble.UNAVAILABLE
            problems.isNotEmpty() -> EffectTrouble.NOT_IN_CONTROL
            else -> null
        }
        _state.update { it.copy(effectTrouble = trouble) }
    }

    /** Refreshes [PlaybackState.positionMs] from the player; call on a UI ticker while playing. */
    fun syncPosition() {
        runCatching {
            player?.let { mp ->
                if (_state.value.phase == Phase.PLAYING) {
                    _state.update { it.copy(positionMs = mp.currentPosition) }
                }
            }
        }
    }

    /** The player's own position right now, or null when there is no prepared player. The notice reads this: the UI ticker stops in the background. */
    fun livePositionMs(): Int? = runCatching { player?.currentPosition }.getOrNull()

    /**
     * Whether the audio mode allows playing now (one line in the always-on log when it does not). An unreadable mode is
     * refused. Main thread only.
     */
    private fun callAllowed(): Boolean {
        val ctx = appContext ?: return false
        val gate = callGate ?: callGateFor(ctx).also { callGate = it }
        val mode = gate.mode()
        if (gateOpen(gate, mode)) return true
        note(ctx, SafeLine.of(UiLines.PLAYBACK_REFUSED_IN_CALL, Arg.status(mode)))
        return false
    }

    /**
     * Re-reads the audio mode and drops "waits for the call" when it is back to normal. Android 11 has no mode listener, so
     * the app calls this when it comes to the screen; later versions also get it from the listener.
     */
    fun recheckCallGate() {
        val ctx = appContext ?: return
        if (!_state.value.blockedByCall) return
        val gate = callGate ?: callGateFor(ctx).also { callGate = it }
        if (gateOpen(gate, gate.mode())) _state.update { it.copy(blockedByCall = false) }
    }

    /** Pauses a playing track when the audio mode leaves normal, and clears the "waits" state when it returns (API 31+). */
    private fun watchMode() {
        val ctx = appContext ?: return
        runCatching { modeListener?.close() }
        modeListener = runCatching {
            val gate = callGate ?: callGateFor(ctx).also { callGate = it }
            gate.listen { mode -> onModeChanged(ctx, mode) }
        }.getOrNull()
    }

    /** The mode allows playing and no other call (a normal-mode VoIP call, a carrier call) is live (review R2-M2). */
    private fun gateOpen(gate: CallAudioGate, mode: Int): Boolean = CallAudioGate.allows(mode) && !gate.otherCallLive()

    private fun onModeChanged(ctx: Context, mode: Int) {
        // The one NORMAL event arrives while the recorder or telephony may still report the call, so the mode alone clears
        // the wait and Play is offered again; the Play tap re-runs the full gate (mode, carrier, tracked VoIP call).
        if (CallAudioGate.allows(mode)) {
            if (_state.value.blockedByCall) _state.update { it.copy(blockedByCall = false) }
            return
        }
        if (_state.value.phase == Phase.PLAYING) {
            pause()
            note(ctx, SafeLine.of(UiLines.PLAYBACK_PAUSED_MODE, Arg.status(mode)))
        }
        if (_state.value.phase == Phase.PAUSED || _state.value.phase == Phase.LOADING) _state.update { it.copy(blockedByCall = true) }
    }

    /** Stops playback and resets to idle. */
    fun stop() {
        cancelOpen()
        releasePlayer()
        _state.update { PlaybackState() }
    }

    /** Releases the underlying player. Call from `onCleared`. */
    fun release() {
        cancelOpen()
        releasePlayer()
        _state.update { PlaybackState() }
    }

    private fun releasePlayer() {
        runCatching { modeListener?.close() }
        modeListener = null
        giveUpAudio()
        // The effects first: they belong to the player's session and go with it.
        runCatching { effects?.release() }
        effects = null
        effectsUnmade = null
        reportedProblems.clear()
        runCatching { player?.release() }
        player = null
    }
}

/**
 * How an opened recording is handed to a [MediaPlayer]: the same two ways `MediaPlayer.setDataSource(Context, Uri)` itself chooses
 * between (AOSP `attemptDataSource`), so opening the descriptor ourselves changes nothing about what plays.
 */
object PlaybackSource {

    /** A descriptor that knows its length is given to the player with its range; one that does not ([AssetFileDescriptor.UNKNOWN_LENGTH]) goes whole. */
    fun usesRange(declaredLength: Long): Boolean = declaredLength >= 0L

    fun bind(player: MediaPlayer, afd: AssetFileDescriptor) {
        if (usesRange(afd.declaredLength)) player.setDataSource(afd.fileDescriptor, afd.startOffset, afd.declaredLength)
        else player.setDataSource(afd.fileDescriptor)
    }
}
