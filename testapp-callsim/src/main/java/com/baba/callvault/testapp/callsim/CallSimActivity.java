/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.testapp.callsim;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.telecom.PhoneAccount;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.util.Log;
import android.widget.TextView;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * A VoIP call app in miniature, for the G03-A emulator runs (BabApps #433, #450). Debug only; never shipped.
 *
 * Start:  adb shell am start -n <pkg>/com.baba.callvault.testapp.callsim.CallSimActivity --es parts mode,capture,play,telecom
 * Stop:   adb shell am start -n <pkg>/com.baba.callvault.testapp.callsim.CallSimActivity --es parts stop
 *
 * parts (comma list, default by flavor: full = mode,capture,play,telecom; modeonly = mode):
 *  - mode:    AudioManager MODE_IN_COMMUNICATION (the audio-mode owner)
 *  - capture: an AudioRecord with source VOICE_COMMUNICATION, read continuously (the call-voice capture owner)
 *  - mic:     an AudioRecord with source MIC instead (a dictation-style app; never a call-voice capture)
 *  - play:    an AudioTrack with usage VOICE_COMMUNICATION playing a quiet tone (the call-voice player)
 *  - telecom: a self-managed PhoneAccount and an outgoing self-managed call held ACTIVE (dumpsys telecom: tpac = this app)
 * Every step logs one line under the tag CallSim (adb logcat -s CallSim).
 */
public class CallSimActivity extends Activity {

    static final String TAG = "CallSim";

    private final CallSimAudio audio = new CallSimAudio();
    private TextView status;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        status = new TextView(this);
        status.setPadding(32, 32, 32, 32);
        setContentView(status);
        handle(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handle(intent);
    }

    @Override
    protected void onDestroy() {
        stopAll();
        super.onDestroy();
    }

    private void handle(Intent intent) {
        String raw = intent == null ? null : intent.getStringExtra("parts");
        if (raw == null || raw.trim().isEmpty()) raw = getPackageName().endsWith(".modeonly") ? "mode" : "mode,capture,play,telecom";
        Set<String> parts = new HashSet<>(Arrays.asList(raw.trim().split("\\s*,\\s*")));
        if (parts.contains("stop")) {
            stopAll();
            show("stopped");
            return;
        }
        stopAll();
        AudioManager am = getSystemService(AudioManager.class);
        if (parts.contains("mode")) {
            am.setMode(AudioManager.MODE_IN_COMMUNICATION);
            log("mode=IN_COMMUNICATION uid=" + android.os.Process.myUid());
        }
        if (parts.contains("telecom")) placeSelfManagedCall();
        if (parts.contains("capture")) log("capture VOICE_COMMUNICATION started=" + audio.startCapture(MediaRecorder.AudioSource.VOICE_COMMUNICATION));
        else if (parts.contains("mic")) log("capture MIC started=" + audio.startCapture(MediaRecorder.AudioSource.MIC));
        if (parts.contains("play")) log("play VOICE_COMMUNICATION started=" + audio.startPlayback());
        show("running: " + raw + " (uid " + android.os.Process.myUid() + ")");
    }

    private void placeSelfManagedCall() {
        try {
            TelecomManager tm = getSystemService(TelecomManager.class);
            PhoneAccountHandle handle = new PhoneAccountHandle(new ComponentName(this, CallSimConnectionService.class), "callsim");
            PhoneAccount account = PhoneAccount.builder(handle, "CallSim")
                .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                .addSupportedUriScheme(PhoneAccount.SCHEME_SIP)
                .build();
            tm.registerPhoneAccount(account);
            Bundle extras = new Bundle();
            extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle);
            tm.placeCall(Uri.fromParts(PhoneAccount.SCHEME_SIP, "callsim-test", null), extras);
            log("telecom self-managed call placed");
        } catch (Throwable t) {
            log("telecom failed: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private void stopAll() {
        audio.stop();
        CallSimConnectionService.endAll();
        AudioManager am = getSystemService(AudioManager.class);
        if (am != null && am.getMode() == AudioManager.MODE_IN_COMMUNICATION) am.setMode(AudioManager.MODE_NORMAL);
    }

    private void show(String text) {
        log(text);
        if (status != null) status.setText("CallSim\n" + text);
    }

    static void log(String line) {
        Log.i(TAG, line);
    }
}
