/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.testapp.callsim;

import android.telecom.Connection;
import android.telecom.ConnectionRequest;
import android.telecom.ConnectionService;
import android.telecom.DisconnectCause;
import android.telecom.PhoneAccountHandle;

import java.util.ArrayList;
import java.util.List;

/** The test app's self-managed calls (debug only): an outgoing call goes ACTIVE at once and stays until stop. */
public class CallSimConnectionService extends ConnectionService {

    private static final List<Connection> LIVE = new ArrayList<>();

    @Override
    public Connection onCreateOutgoingConnection(PhoneAccountHandle account, ConnectionRequest request) {
        Connection c = new Connection() {
            @Override public void onDisconnect() { end(this); }
            @Override public void onAbort() { end(this); }
        };
        c.setConnectionProperties(Connection.PROPERTY_SELF_MANAGED);
        c.setAudioModeIsVoip(true);
        c.setActive();
        synchronized (LIVE) { LIVE.add(c); }
        CallSimActivity.log("telecom connection ACTIVE");
        return c;
    }

    @Override
    public void onCreateOutgoingConnectionFailed(PhoneAccountHandle account, ConnectionRequest request) {
        CallSimActivity.log("telecom outgoing connection failed");
    }

    static void endAll() {
        List<Connection> all;
        synchronized (LIVE) { all = new ArrayList<>(LIVE); LIVE.clear(); }
        for (Connection c : all) end(c);
    }

    private static void end(Connection c) {
        c.setDisconnected(new DisconnectCause(DisconnectCause.LOCAL));
        c.destroy();
        synchronized (LIVE) { LIVE.remove(c); }
    }
}
