/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.content.Context
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.utils.safelog.SafeLine

/** The app-side always-on line of the recorder's trust (W3-G13 §17.3): one typed line on the transport timeline, outside server/, which is the recorder's own code. */
object TrustLog {
    fun event(context: Context, line: SafeLine) = TransportTimeline.event(context, line)
}
