/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server;

import android.os.Bundle;

/**
 * CallVault Plan 5 — PRODUCTION recorder command channel.
 *
 * Implemented by the detached, privileged shell-uid recorder daemon
 * ([com.baba.callvault.server.RecorderServer]) and called BY THE APP over a raw binder
 * (no ADB), even while Wireless debugging is OFF. The daemon runs scrcpy-server + the muxer; the APP
 * owns metadata (SAF filename, call-log lookups) and merely hands the daemon a writable output fd.
 *
 * KISS simplification vs the Plan 5 draft signature: recording metadata stays APP-side, so the
 * interface only carries what the daemon needs (source/codec/bitRate + the output fd). The app names
 * the SAF file and performs call-log lookups itself, exactly as
 * [com.baba.callvault.services.recording.AudioRecordingEngine] does today.
 *
 * Mirrors Shizuku's IShizukuService command-channel pattern.
 */
interface IRecorderService {

    /**
     * Starts a recording session. The daemon launches scrcpy-server with the given [source]/[codec]/
     * [bitRate] and muxes the captured audio into [outFd] (a writable fd the APP opened from its SAF
     * file — the privileged daemon writes through it). No-op + rejected if already recording.
     *
     * @param source  scrcpy `audio_source` cliKey (ScrcpyAudioSource.cliKey, e.g. "voice-call").
     * @param codec   scrcpy `audio_codec` cliKey (ScrcpyAudioCodec.cliKey, e.g. "opus").
     * @param bitRate Encoder bit rate in bps.
     * @param outFd   Writable output file descriptor opened by the APP from its SAF recording file.
     */
    void startRecording(String source, String codec, int bitRate, in ParcelFileDescriptor outFd);

    /** Stops the active recording, finalising the container trailer. Idempotent. */
    void stopRecording();

    /** Returns true while a recording session is active. */
    boolean isRecording();

    /** Stops any active recording and terminates the daemon process. */
    void destroy();

    /**
     * "Resilient recording" (audio-capture handoff, Option B). The daemon creates a privileged
     * AudioRecord for [source] at [sampleRate], extracts the IAudioRecord binder + cblk ashmem fd, and
     * DELIVERS them to the app's provider ("sendHandoff"). The app then holds its own ref (keep-alive)
     * and reads the ring + encodes into ITS OWN output fd — so the recording SURVIVES the daemon being
     * killed mid-call. The push delivery runs synchronously inside this call, so on a true return the
     * app has USUALLY started capturing — but the caller must confirm via the app-side capture state
     * (this return only reflects that the daemon delivered, not that the app-side encode actually began).
     *
     * @param source     scrcpy `audio_source` cliKey (must map to a real MediaRecorder.AudioSource;
     *                   output/playback are not supported and must use startRecording instead).
     * @param sampleRate Capture sample rate in Hz (e.g. 48000).
     * @param channels   Preferred channel count (2 for voice-call to capture both directions, 1 for
     *                   mono sources). The daemon may fall back to mono and reports the ACTUAL count in
     *                   the delivery.
     * @return true if the daemon created the track and delivered the handoff to the app (delivery only;
     *         the app confirms live capture separately).
     */
    boolean startHandoff(String source, int sampleRate, int channels);

    /**
     * Arms the VoIP capture policy (a loopback-render AudioMix on USAGE_VOICE_COMMUNICATION playback).
     *
     * MUST be called BEFORE a VoIP call's audio track is created — Android fixes a track's routing at
     * creation, so arming mid-call leaves the call permanently unattached and the recording silent.
     * Arm when the feature is switched on, not when a call starts. Idempotent, and free while idle:
     * an armed policy holds no wakelock and no active record track.
     *
     * @return true if the policy is registered (false when the device does not permit it, most often
     *         a missing CAPTURE_VOICE_COMMUNICATION_OUTPUT on the shell package).
     */
    boolean armVoipCapture();

    /** Unregisters the VoIP capture policy. Idempotent. */
    void disarmVoipCapture();

    /**
     * Records a VoIP call, both directions, into [outFd]: the far party from the armed policy's
     * loopback sink and the near party from the microphone, mixed to mono with the chosen codec.
     * Requires [armVoipCapture] to have been called before the call began. Stop with stopRecording().
     *
     * @return true if capture started.
     */
    boolean startVoipRecording(String codec, int bitRate, in ParcelFileDescriptor outFd);

    /**
     * Whether the far party was ever audible in the last VoIP recording.
     *
     * False means the app opted out of capture, or this OEM build did not attach the call to our mix —
     * indistinguishable from here, and in both cases the user gets a one-sided recording. Queried after
     * stopping so the app can say so rather than leaving them to discover it later.
     */
    boolean voipFarPartyHeard();

    /**
     * The uid of the app whose VoIP call is in progress, or -1 if it cannot be determined.
     *
     * Read from the audio system — the owner of the `USAGE_VOICE_COMMUNICATION` playback track, which
     * is the very stream being recorded — so it cannot name the wrong app. Only the daemon can ask:
     * playback configurations are anonymised for callers without MODIFY_AUDIO_ROUTING.
     *
     * A uid rather than a package because the daemon holds no Context; the app maps it with
     * PackageManager, which handles shared uids and work profiles correctly.
     */
    int voipCallAppUid();

    /**
     * Best-effort name of the person on the call, from the given package's ongoing notification.
     *
     * Scoped to the package resolved from {@link #voipCallAppUid} so a name can never be paired with
     * the wrong app. Null whenever the app does not publish one.
     */
    String voipCallerName(String packageName);

    /**
     * Unsupported since 2.5.2: always returns false and touches nothing. The slot is kept (see RecorderTransactionCodesTest).
     * It was Track A's held track, declined research; check out the commit before the removal to see it.
     */
    boolean startHandoffHeld(String source, int sampleRate, int channels);

    /** Releases the daemon's held handoff AudioRecord (frees the capture input). Idempotent. */
    void stopHandoff();

    /**
     * Speaker turns observed during the recording that just stopped, or "" when there are none.
     *
     * Queried AFTER stopRecording(), mirroring {@link #voipFarPartyHeard} — the daemon gathers this
     * during capture and the app collects it once the file is finalised.
     *
     * The capture puts the two call directions on separate stereo channels; comparing their energy
     * before the mono downmix yields exact speaker turns at no cost to the audio, which is written
     * unchanged. Encoded by SpeakerTurnCodec as "startMs:channel" pairs joined by ";".
     *
     * Empty is a normal answer, not an error: a mono capture carries no direction information, and
     * the scrcpy fallback never sees the raw channels. Callers must also tolerate this method being
     * absent altogether — a warm daemon from an older build predates it, and that must degrade to "no
     * speaker data" rather than fail the recording that just completed.
     *
     * Channels are reported as A and B rather than near and far: which index is the near party is an
     * OEM detail Android never specifies, so the mapping is learned separately and applied when the
     * transcript is displayed.
     */
    String speakerTurns();

    /**
     * Allows an app op for a package, returning whether it is allowed AFTERWARDS.
     *
     * Appended at the END of this interface deliberately. The methods here have implicit transaction
     * ids taken from their position, so inserting anywhere else renumbers everything below it and a
     * daemon left running by the previous version would answer the wrong call. RecorderTransactionCodesTest
     * pins the numbering.
     *
     * Needs shell (uid 2000), which both hosts provide; NOT root. The result is read back from the
     * system rather than taken from the command's exit code, because the uid-level variant of this
     * command exits 0 while doing nothing — see PrivilegedGrants.
     */
    boolean grantAppOp(String packageName, String opName, int userId);

    /**
     * Makes a package a holder of a role, returning whether it holds it AFTERWARDS.
     *
     * False usually means the package does not QUALIFY for the role (e.g. CallVault is refused
     * android.app.role.DIALER while it declares no android.intent.action.DIAL component) rather than
     * that the caller lacked privilege. Root would not change that.
     */
    boolean grantRole(String roleName, String packageName, int userId);

    /**
     * The uid this recorder process is running as: 2000 for shell, 0 when Shizuku itself was started
     * as root (Sui, or a rooted start).
     *
     * Asked rather than assumed, because it decides what the grants above can reach, and because
     * "Shizuku is running" says nothing about which of the two it is.
     */
    int hostUid();

    /**
     * Kills any leftover CallVault ADB daemon (our detached app_process recorder), from inside this
     * shell-uid process.
     *
     * Appended at the END, like everything else here: the transaction ids are positional.
     *
     * Needed because the two backends are started by completely different machinery. Our own daemon is
     * setsid-detached and survives the app, so switching to Shizuku mode leaves it running — and then
     * TWO shell-uid recorders exist, either of which may hold the binder the app talks to. Measured on
     * the OP9: an app in Shizuku mode recorded a call through the leftover ADB daemon.
     *
     * Deliberately narrow: it matches only the daemon's own main class, which a Shizuku-hosted service
     * never runs under (its process is named <package>:recorder), so this can never kill itself.
     */
    void killStaleRecorders();

    /**
     * Turns the daemon's in-memory diagnostic ring on or off, mirroring the user's logging preference.
     *
     * Appended at the END, like everything else here: the transaction ids are positional.
     *
     * The daemon cannot answer this for itself — it runs as shell, in another process, with no access
     * to the app's preferences — so the app has to tell it. Off by default, so a user who has never
     * enabled logging has nothing collected anywhere.
     */
    void setDiagnosticsEnabled(boolean enabled);

    /**
     * Returns the daemon's collected log lines and clears them.
     *
     * Without this, a debug export contains **nothing at all** from the process that owns the
     * microphone: the daemon cannot write to the app's private files directory, so its lines go to
     * logcat and nowhere else. A stuck-microphone report on 2026-08-25 could not be diagnosed for
     * exactly that reason — whether the daemon released its AudioRecord was the question, and the
     * export could not show it.
     *
     * Each line is already formatted and redacted the same way the app's own lines are, so the two can
     * simply be merged and sorted by their timestamps.
     */
    String[] drainDiagnostics();

    /**
     * Pauses or resumes an in-flight VoIP recording.
     *
     * Appended at the END of this interface on purpose: AIDL assigns transaction ids in declaration
     * order, so inserting anywhere else would renumber every method after it and a daemon from a
     * previous build would answer the wrong call. The app must still tolerate this being absent —
     * a daemon left over from an older APK simply does not implement it.
     *
     * Paused chunks are read from the capture queues and dropped, so the microphone is never touched
     * and the feeder threads never back up; nothing reaches the encoder, which means paused time is
     * absent from the file exactly as it is on the carrier path.
     */
    void setVoipPaused(boolean paused);

    /**
     * Holds an app-call recording open across a carrier call, or resumes it afterwards.
     *
     * Distinct from {@link #setVoipPaused} in the one way that matters: a pause keeps the
     * microphone, a suspend gives it up. It must — a second voice AudioRecord open during a carrier
     * recording silently drops the user's own side of the phone call, so holding our mic through one
     * would trade a split app recording for a half-broken phone recording.
     *
     * The encoder, muxer and output file stay open throughout, which is what lets the app call
     * continue into the SAME file once the phone call is over.
     */
    void setVoipSuspended(boolean suspended);

    /**
     * Runs one of a fixed set of diagnostic dumps as the shell user and returns its output.
     *
     * This is how the system half of a debug report is collected. It used to be gathered by the app
     * opening its own ADB shell — seven round-trips, each able to reconnect, behind a 45-second
     * budget — which silently produced half a report on any phone whose transport was unhealthy.
     * The daemon is already the shell user and already reachable over this binder, so it needs no
     * Wireless Debugging, no WRITE_SECURE_SETTINGS and no transport at all.
     *
     * {@code key} NAMES a dump; it is never a command. The daemon holds the whitelist, so nothing
     * that reaches this binder can choose what runs. {@code arg} is used only by the logcat-size
     * restore and is refused unless it is a plain buffer size.
     *
     * @return the dump's output, or null if the key is unknown or the dump failed.
     */
    String diagnosticDump(String key, String arg);

    /**
     * What the capture noticed about its own health during the recording that just ended, as a short
     * one-line summary, or {@code ""} when nothing went wrong — which is the normal answer.
     *
     * Read after {@code stopRecording}, like {@code speakerTurns}. It exists because the daemon's own
     * log reaches a bug report only through logcat, which only exists if the reporter happened to have
     * debug logging on BEFORE the call. Issue #28b needs the opposite: a fact about a call that has
     * already happened, in a report from someone who was not debugging at the time.
     */
    String captureDiagnostics();

    /**
     * The APK this recorder process was started from.
     *
     * A {@code daemon(true)} Shizuku service outlives an app update and goes on answering from an APK
     * that no longer exists — until a call needs the scrcpy jar out of it and records nothing. The app
     * compares this with the APK installed now and retires a host that does not match. A host too old
     * to have this method fails the call, which the app reads as the same answer.
     *
     * LAST in the file on purpose: transaction codes are positional, and an older host must keep
     * understanding every method above.
     */
    String hostApkPath();

    /**
     * Whether the given package's call has been answered, from the call timer on its ongoing
     * notification: 1 answered, 0 still ringing, -1 an ongoing notification without a timer (this
     * app never says), -2 no ongoing notification at all (not posted yet, or already gone).
     * Polled by "start when they answer".
     *
     * Appended last: transaction codes are positional, and an older host must keep answering the
     * codes it knows (see RecorderTransactionCodesTest).
     */
    int voipCallAnswered(String packageName);

    /**
     * Call-free capture self-test: arms the VoIP policy, opens the far-side sink and a MIC record,
     * plays a short USAGE_VOICE_COMMUNICATION tone and reports states and levels as one line.
     * Diagnostic only. Since 2.5.2 it answers "refused: <reason>" and does nothing when a capture is running, the policy is armed,
     * the audio mode is a call mode or cannot be read. Appended last for the same transaction-code reason as above.
     */
    String captureSelfTest();

    /**
     * Approves the current Wi-Fi network for Wireless debugging, as the "Allow on this network?" prompt's
     * Allow button does. Returns a [NetworkApproval] name. Appended: ids are positional.
     */
    String approveWirelessDebuggingNetwork(boolean alwaysAllow);

    /**
     * Whether the NEXT startRecording / startVoipRecording keeps the two sides of the call on separate
     * channels instead of mixing them to mono (#74). Consumed by that start: the app sets it before
     * every start, and a start it was not set for records mono, so a stale value can never leak into a
     * later call. The daemon still encodes mono when the capture or the encoder cannot do stereo.
     *
     * Appended last: transaction codes are positional. A daemon from an older APK does not have this
     * method; the app tolerates that, and the recording is simply mono, as it always was.
     */
    void setEncodeStereo(boolean stereo);

    /**
     * Like {@link #voipCallAppUid}, but never answers with a uid in [skipUids]: the app passes the uids
     * it already found not to be a calling app (System UI, a battery app...), so every source in the
     * daemon (playback configuration, mode owner, dump) can answer with the next candidate instead of
     * repeating the same wrong one (BabApps item 103).
     *
     * Appended last: transaction codes are positional. A daemon from an older APK lacks it; the app then
     * falls back to voipCallAppUid and rejects the uid itself.
     */
    int voipCallAppUidSkipping(in int[] skipUids);

    /**
     * The structural facts of the given package's call notification (category, action count,
     * android.callType, call timer, ongoing, an incoming flag), as one `key=value;` line, or "" when
     * it has no call-like notification. Read once at the start of an app call to tell in from out
     * (BabApps item 113); no text of the notification crosses, so no name or number.
     *
     * Appended last: transaction codes are positional. A daemon from an older APK lacks it; the app
     * then reads no direction, which is how it always was.
     */
    String voipCallFacts(String packageName);

    /**
     * Approves ({@code allow}) or removes a notification listener component for the given user, as
     * {@code cmd notification allow_listener} does, and returns what it answered. Used to switch the
     * ring listener on (BabApps item 113). Appended last: transaction codes are positional.
     */
    String notificationListenerAccess(String component, boolean allow, int userId);

    /**
     * Shizuku mode (review N15): approves the current Wi-Fi access point for Wireless debugging, always-allow,
     * unless its key (salted with [salt]) is in [knownKeys], and puts Wireless debugging back off when it was off
     * before. Only in Shizuku's tcp mode. Returns an encoded KeptSwitchResult. Appended last: transaction codes are
     * positional. A daemon from an older APK lacks it; the app reads no answer and approves nothing.
     */
    String approveWifiNetworkKeepingSwitch(in String[] knownKeys, String salt);

    /**
     * Shizuku mode (review N15): starts ({@code on}) or stops the recorder's own Wi-Fi join watch, which approves each
     * access point the phone joins as approveWifiNetworkKeepingSwitch does. One registration per recorder process,
     * however often this is called; the app calls it on every recorder connection. [knownKeys] and [salt] as above.
     * Returns whether the recorder is watching afterwards. Appended last: transaction codes are positional. A
     * daemon from an older APK lacks it and answers false; the app then checks the current network itself.
     */
    boolean armWifiJoinWatch(boolean on, in String[] knownKeys, String salt);

    /**
     * The watch's always-on log lines not yet handed to the app, each an encoded WifiJoinEvent, oldest first; the
     * recorder forgets them once returned. Appended last: transaction codes are positional.
     */
    String[] drainWifiJoinEvents();

    /**
     * Stops and releases every capture this recorder ever opened that is still open, force-kills a scrcpy child it
     * remembers, and reports what it did and which recordings the audio service listed before and after, as one encoded
     * StrayReleaseReport line. Refuses (a report that says so) while a recording is running. Used to clear a stuck
     * microphone indicator without ending the recorder (GitHub #92). Appended last: transaction codes are positional.
     * A daemon from an older APK lacks it; the app then goes on to the next step.
     */
    String releaseStrayCaptures();

    /**
     * Standalone daemon only: starts a successor recorder process (the way the launcher starts one, no ADB), carrying
     * the one-time [nonce]. The successor delivers its binder like a fresh daemon; the app, seeing the nonce, ends this
     * recorder before the successor is armed. Refuses (answer starts with "refused:") while recording, when
     * [expectedApk] is not the apk this recorder runs from, or in a Shizuku-hosted recorder. Answers "started ..." once
     * the successor process was started. Appended last: transaction codes are positional. A daemon from an older APK
     * lacks it; the call then answers null.
     */
    String respawnSuccessor(String expectedApk, String nonce);

    /**
     * Writes one allow-listed `adb_*` global setting as the shell (uid 2000), the way `settings put global` does, and
     * answers `ok`, `refused: ...` (key or value not on the list, or a recording is running) or `failed: ...`.
     * Android 17 QPR3 Beta 3 and later no longer lets an app write these keys (MANAGE_DEBUGGING), but the shell can; the
     * app asks its live recorder first (BabApps #407). Present in both recorder hosts, as RecorderServiceImpl is shared.
     * Appended last: transaction codes are positional. A daemon from an older APK lacks it; the app then goes on to
     * its next way of writing.
     */
    String setDebuggingSetting(String key, String value);

    /**
     * Puts CallVault itself on the battery allow-list as the shell (uid 2000), the way `cmd deviceidle whitelist
     * +<package>` does, so Android lets the app start its foreground service from the background (BabApps #421). Only the
     * recorder's own package, never one the caller names. Answers `ok`, `refused: call in progress (...)` while a
     * recording runs, or `failed: ...`. Present in both recorder hosts, as RecorderServiceImpl is shared. Appended last:
     * transaction codes are positional. A daemon from an older APK lacks it; the app then leaves the setting alone.
     */
    String allowBatteryUse();

    /**
     * The direct capture's CURRENT run of exact digital zeros in ms (after the first sound), or -1 when no capture is
     * running (BabApps #416). Read once a second during a carrier call so the app asks for the call-hold state only while
     * the capture is zero for a while. Present in both recorder hosts, as RecorderServiceImpl is shared. Appended last:
     * transaction codes are positional. A daemon from an older APK lacks it; the app then never judges a call part silent.
     */
    long liveZeroRunMs();

    /**
     * The direct capture's CURRENT run of windows in which ANY channel is exact digital zero, in ms (after the first sound), or -1
     * when no capture is running (BabApps #432). Read once a second during a carrier call: when one side of a two-channel capture
     * goes to zeros the app reads the Microphone access toggle, even while the other side still has sound. Present in both
     * recorder hosts, as RecorderServiceImpl is shared. Appended last: transaction codes are positional. A daemon from an older
     * APK lacks it; the app then reads the toggle only at the start and six seconds in.
     */
    long liveAnyChannelZeroRunMs();

    /**
     * Both live zero runs in ONE transaction (BabApps #432): [0] the run in which every channel is exact zero, [1] the run in
     * which any channel is, each in ms or -1 when no capture is running. Read once a second during a carrier call, so the app
     * makes one binder call per tick instead of two. A daemon from an older APK lacks it; the app then asks the two single getters.
     */
    long[] liveZeroRunsMs();

    /**
     * Who is on the app call, from every source the audio system and Telecom give (G03-A, BabApps #433 and #450): the live
     * recording configurations (uid, source, silenced), the call-voice players, the audio-mode owner, and, only when one of
     * [excludedUids] captures or plays call voice or [readTelecom] is set, the mode owner from the dump and the Telecom calls.
     * Answers one `v1;`-prefixed line (see VoipCallCandidates); never empty. Bounded inside the recorder to 750 ms. Telecom's
     * text never crosses: only package names. Appended last: transaction codes are positional. A daemon from an older APK
     * lacks it; the proxy then reads an empty reply, which the app treats as every source unread (record, never skip).
     */
    String voipCallCandidates(in int[] excludedUids, boolean readTelecom);

    /**
     * G02-E (BabApps #432): startRecording with the AAC sample journal's fd (opened by the app, append-only, preamble written).
     * The app calls it only when recorderApiLevel() >= 1, chosen before the start; never as a retry.
     */
    void startRecording2(String source, String codec, int bitRate, in ParcelFileDescriptor outFd, in ParcelFileDescriptor journalFd);

    /** G02-E: startVoipRecording with the journal fd. A false is a real refusal, never "old recorder". */
    boolean startVoipRecording2(String codec, int bitRate, in ParcelFileDescriptor outFd, in ParcelFileDescriptor journalFd);

    /**
     * G02-E: 1 for a recorder that knows the two methods above. A recorder built before them does not know this transaction:
     * its onTransact returns false and the proxy reads 0 from the empty reply, so 0 means "old recorder". Appended last of all.
     */
    int recorderApiLevel();

    /**
     * What the recorder (as the shell user) saw around a change of Wireless debugging at wall-clock [atEpochMs], within a few seconds
     * either way (BabApps #434): the access point's hash, whether the system logged a network change, an ADB TLS connect or a new
     * shell-uid process that is not ours, a Shizuku server that has just started, and which window has the focus. One short line
     * (`v1;key=value;...`), verdict-sized: never raw log text, names or SSIDs. Every read is bounded; a probe that cannot run answers
     * `na`. Present in both recorder hosts, as RecorderServiceImpl is shared. Appended last: transaction codes are positional. A daemon
     * from an older APK lacks it; the app then holds the change as unknown, never as "no".
     */
    String wdEvidence(long atEpochMs);

    /**
     * What the recorder saw of Wireless debugging while the app may have been dead (BabApps #454, G04-A round 6): FACTS only, as versioned lines, at most 64.
     * The first line is a header `v1;H;<boot>;<lastSeq>;<mode>`, then this boot's records after the cursor ([bootId], [seq]), oldest first, a PAGE of at most 64 (the caller pages
     * with the last seq it got, until it reaches the header's lastSeq); with a negative [bootId], the newest 64 records of any boot. Answered from memory, never from a file.
     * Null, empty or another version means "unknown" to the app, never "nothing happened". Present in both recorder hosts, as RecorderServiceImpl is shared.
     * Appended last: transaction codes are positional.
     */
    String[] wdWatchSince(int bootId, long seq);

    /**
     * G04-D2 (BabApps #492, #116 part b): asks THIS (possibly stale, after an install-over) recorder to start a successor from the
     * INSTALLED apk [installedApk], with the one-time [nonce] the app made itself. Answers `started` or a closed refusal
     * `refused:<CODE>` (see HandoverRefusal); never starts anything while a recording runs. A daemon from an older APK lacks this
     * transaction: its onTransact returns false and the proxy reads null, so null means "not supported", never "refused".
     * Slot first+48 (AIDL-SLOTS.md). Appended last: transaction codes are positional.
     */
    String handoverToInstalled(String installedApk, String nonce);

    /**
     * G02-D2 (BabApps #400, design W5-G02-D2 r3.1): the app's handoff capture ended while the call is still up. Release the delivered
     * old input, prove it gone from audio policy and AudioFlinger, open a NEW VOICE_CALL capture and stream it as raw PCM-16 into
     * [pcmOut], with control events (FIRST, GAP, RESTORED, END; fixed 24-byte records, written before the PCM they refer to) into
     * [ctlOut]. [callToken] is unique per call across app restarts and never 0. Answers one `v1;`-prefixed line (TakeoverReply),
     * bounded by the app to 4 s: an answer that does not parse, or none, is UNKNOWN to the app, which then calls stopHandoff.
     * The app calls it only when recorderApiLevel() >= 3 (slot first+49, AIDL-SLOTS.md 2026-12-03: G04-D2's handoverToInstalled is first+48 at level 2). Appended last: transaction codes are positional.
     */
    String takeOverCapture(in ParcelFileDescriptor pcmOut, in ParcelFileDescriptor ctlOut, String source, int sampleRate, int channels, long callToken);
    /**
     * G02-D3 (BabApps #393, design W5-G02-D3 r1.1 §5): changes WHICH source the far side of a carrier recording comes from, or probes whether a
     * change is safe. [target] is `SINK`, `VC_FAR` or `MIC_NEAR`, optionally followed by `;uids=<csv>;ims=<0|1>` (the carrier uid set, built by the app).
     * [flags]: CHECK 1, PROBE 2, PROBE_CANCEL 4, CANDIDATE_OPEN 8, CANDIDATE_CLOSE 16; 0 is the switch itself; never two at once. [seq] grows per call
     * on [callToken]; a repeated or older one answers REFUSED_STALE_SEQ, so a binder retry never repeats an action. Every answer is one `v1;`-prefixed
     * line that carries `far=`, `near=` and `seq=`. A recorder built with the feature off answers REFUSED_DISABLED to everything.
     * The app calls it only when recorderApiLevel() >= 4 (slot first+50, AIDL-SLOTS.md 2026-12-03). Appended last: transaction codes are positional.
     */
    String switchCallSource(String target, long callToken, int seq, int flags);

    /**
     * BabApps #522: the app saw an accessibility setting change during an app call (ENABLED_ACCESSIBILITY_SERVICES or ACCESSIBILITY_ENABLED). Android
     * rewrites the audio policy's accessibility-uid list on every such change, which drops the recorder's uid from it; the recorder puts it back and,
     * if it had to write it, re-takes its near capture once. [reason] is a versioned payload, `v1;<call_start|app_observer>[;apps=<uid>,...]`: the uids of the
     * enabled accessibility services as AudioService computes them (the recorder merges them into the list and drops the ones that are no longer enabled);
     * without `apps=` the recorder works from the list it reads. The recorder caps and validates it and never trusts other text.
     * Answers at once with `v1;queued` (the list work runs on the recorder's worker), `v1;no-call` (nothing is recording); null from a recorder that lacks
     * the transaction (an older APK answers an empty reply), which the app reads as "nothing to do": such a recorder keeps no list.
     * Slot first+51, recorded in the coordinator's slot ledger outside the repo. The recorder API level is NOT raised: the answer's own `v1;` prefix and the
     * null of an old recorder carry the version, so no other level check moves. Appended last: transaction codes are positional.
     */
    String reassertA11yUid(String reason);

    /**
     * BabApps #554 (design 2026-12-09-design-554-trusted-wifi.md): the trusted-Wi-Fi ops the app's TrustJoinRunner asks the shell for, one
     * slot for all of them: [op] is `snapshot`, `identity`, `allow` ([args]: `bssid/hexname` entries, at most 8), `disableProven` or `guard`.
     * Every answer is one `v1;`-prefixed line (WifiTrustWire); only `allow` acts, and it only calls `allowWirelessDebugging` (never a write of the
     * switch). Refused with `busy` while a recording runs. A recorder from an older APK lacks the transaction and answers null: "unknown", never "no".
     * Slot first+52. Appended last: transaction codes are positional.
     */
    String wifiTrust(String op, in String[] args);

    // ---- Call watch (design 2026-12-10-research-clear-all-return.md §5, r4; RECORDER_API_LEVEL 5, slots first+53..first+61) ----
    // The app calls none of these while the call-watch kill switch is off (BuildConfig.CALL_WATCH and the beta setting), and none on a
    // recorder below level 5. A recorder from an older APK lacks them: its onTransact returns false and the proxy reads null / false.
    // Appended last: transaction codes are positional.

    /**
     * Arms the watch with [spares] (per spare: audio, journal and facts fds, in that order) and the versioned [policy] (CallWatchPolicy).
     * Answers `OK`, `LOCK_BUSY` (another recorder host holds the watch lock) or `REFUSED:<why>`. First+53.
     */
    String armCallWatch(in ParcelFileDescriptor[] spares, String policy);

    /** Disarms: a live watch session is stopped by its own id, every listener unregistered, the lock closed before the answer. First+54. */
    String disarmCallWatch(String why);

    /**
     * [startRecording2] with an answer: `STARTED:<sessionId>`, `BUSY`, or `WATCH_HAS_IT:<sessionId>` when a live watch session holds the
     * recorder (the app then neither starts nor stops anything; the watch ends its own session). [callKey] names the app's call. First+55.
     */
    String startRecording3(String source, String codec, int bitRate, in ParcelFileDescriptor outFd, in ParcelFileDescriptor journalFd, long callKey);

    /** Stops the session named [sessionId] only: `STOPPED`, `NOT_RUNNING` or `REFUSED:<why>`. Blocks like [stopRecording]. First+56. */
    String stopRecording2(String sessionId);

    /** The app's decision for its call (`RECORDING`, `SKIP`, `OFFER`, `DEFER_ANSWER`), fire-and-forget. First+57. */
    oneway void noteCallDecision(long callKey, String decision);

    /** The watch sessions this recorder holds, one `v1;` line (CallWatchSessions): live and ended, never a number. First+58. */
    String callWatchSession();

    /** Hands an ENDED session over (facts + dup'd fds); `refused` set for a live or unknown id. First+59. */
    Bundle adoptSession(String id);

    /** The app skipped the call a live watch session records: the recorder stops its own session and marks it `discard`. First+60. */
    String discardWatchSession(String id);

    /** The spare ids this recorder holds or reports, one `v1;` line. First+61. */
    String listSpares();

    /**
     * The normal-mode VoIP judge's read (BabApps #579, RECORDER_API_LEVEL 6, slot first+62): the `v1;` live lists of [voipCallCandidates]
     * with nothing excluded, plus the fields [flags] ask for (1 = Telecom through its gate, 2 = Telecom always from a fresh dump, 4 = the running
     * RECORD_AUDIO holders). Never empty, never throws. The app calls it only on a recorder that answers level 6 or more. Appended last:
     * transaction codes are positional.
     */
    String voipJudgeRead(int flags);

    /**
     * Writes the start of the finished app call [captureId], mixed again with the far voice in place, to [pcm] as PCM-16 at 48 kHz, and
     * forgets it (BabApps #698, slot first+63). Answers one `v1;` line (OpeningAnswer): `ok` with the frames written and the delays used, `gone` or `failed`. The app
     * calls it only when that capture's diagnostics carry an `opening: ready` line, which an older recorder never sends, so the API level
     * does not change. [pcm] is opened read-write, never append. Appended last: transaction codes are positional.
     */
    String readOpening(long captureId, in ParcelFileDescriptor pcm);
}
