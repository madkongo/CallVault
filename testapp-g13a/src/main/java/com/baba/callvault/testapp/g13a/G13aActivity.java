/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.testapp.g13a;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

/**
 * G13-A device runs (W3-G13 §8.1, §8.2). Every result is one logcat line under the tag {@code CVG13A}, which
 * tools/device-checks/g13a/g13a-check.sh reads. Start with adb:
 *
 * <pre>
 *   am start -n com.baba.callvault.testapp.g13a/.G13aActivity --es action hammer --ei count 10000   # PIN-3 / A1
 *   am start -n com.baba.callvault.testapp.g13a/.G13aActivity --es action broadcasts               # PIN-3b negative control
 *   am start -n com.baba.callvault.testapp.g13a/.G13aActivity --es action share --ez grant true    # PIN-7 (and false)
 * </pre>
 */
public class G13aActivity extends Activity {
    static final String TAG = "CVG13A";
    private static final String CALLVAULT = "com.baba.callvault";
    private static final Uri RECORDER = Uri.parse("content://com.baba.callvault.recorder");
    private static final String[] DEBUG_RECEIVERS = {
        "com.baba.callvault.debug.StuckMicDebugReceiver",
        "com.baba.callvault.debug.A17WriteBlockDebugReceiver",
        "com.baba.callvault.debug.AutoBlockerDebugReceiver",
        "com.baba.callvault.debug.UserDataDebugReceiver",
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        handle(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handle(intent);
    }

    private void handle(Intent intent) {
        String action = intent.getStringExtra("action");
        if ("hammer".equals(action)) {
            int count = intent.getIntExtra("count", 10000);
            new Thread(() -> hammer(count), "g13a-hammer").start();
        } else if ("broadcasts".equals(action)) {
            broadcasts();
        } else if ("share".equals(action)) {
            share(intent.getBooleanExtra("grant", false));
        } else {
            Log.i(TAG, "unknown action " + action);
        }
    }

    /** PIN-3 / A1: every call must throw SecurityException, without our provider's process being started. */
    private void hammer(int count) {
        int security = 0, other = 0, replies = 0;
        String firstOther = "";
        for (int i = 0; i < count; i++) {
            String method = (i % 2 == 0) ? "sendBinder" : "g13aUnknownMethod";
            try {
                Bundle reply = getContentResolver().call(RECORDER, method, null, new Bundle());
                replies++;
            } catch (SecurityException e) {
                security++;
            } catch (RuntimeException e) {
                other++;
                if (firstOther.isEmpty()) firstOther = e.getClass().getName();
            }
        }
        Log.i(TAG, "hammer done: count=" + count + " securityException=" + security + " other=" + other
            + " replies=" + replies + (firstOther.isEmpty() ? "" : " firstOther=" + firstOther));
    }

    /** PIN-3b negative control: an app without DUMP must not reach any debug receiver (AM logs "Permission Denial"). */
    private void broadcasts() {
        for (String receiver : DEBUG_RECEIVERS) {
            Intent i = new Intent("com.baba.callvault.debug.G13A_NEGATIVE_CONTROL").setComponent(new ComponentName(CALLVAULT, receiver));
            sendBroadcast(i);
        }
        Log.i(TAG, "broadcasts sent: " + DEBUG_RECEIVERS.length);
    }

    /** PIN-7: share this app's guarded audio with CallVault, with or without a read grant. */
    private void share(boolean grant) {
        Uri uri = Uri.parse("content://com.baba.callvault.testapp.g13a.audio/silence.wav");
        Intent send = new Intent(Intent.ACTION_SEND).setType("audio/wav").putExtra(Intent.EXTRA_STREAM, uri)
            .setPackage(CALLVAULT).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (grant) send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(send);
        Log.i(TAG, "share sent: grant=" + grant);
    }
}
