/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.SafeLine

/**
 * The always-on doors of the rescue, repair, publish and retention code, for a line that is already a [SafeLine] (BabApps #484, S2).
 * A [SafeLine] holds only words and typed values of ours, so nothing passed here can carry a name. The old scanner
 * (AlwaysOnLogScanGuardTest) reads a String parameter that appears inside a direct sink call as "forwarded into the log"; calling
 * the sink through here keeps a typed [SafeLine] built from `Arg.recording(name)` from being read as that. F-end removes both.
 */
internal object RescueLog {
    fun record(context: Context, line: SafeLine) = CallEndLog.record(context, line)

    fun usb(context: Context, line: SafeLine) = UsbDebuggingEvents.record(context, line)

    fun drive(context: Context, line: SafeLine) = DriveCopyJournal.record(context, line)
}
