/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

/**
 * The one switch of the #400 recorder takeover (a handoff capture that ends for good is continued by a new recorder-side capture).
 *
 * OFF for 2.5.2 (owner decision 2026-12-07, BabApps #400 / #529). Evidence: on a real OnePlus 12 the takeover was either refused (safe) or it
 * went ahead and logged "resumed after a gap of 765 ms" while about 11 s were missing from the file (the gap is measured from the stall's
 * detection, not from the capture's real end). With it off a call ends exactly as in 2.5.1: the recording ends at the failure, is finalised,
 * and the call verdict is a failure. All takeover code stays in place for 2.5.3; set [TAKEOVER_ENABLED] to true only after the gap is measured
 * from the capture's real end.
 *
 * It also covers the K1 segment end (G02-D3 route/Wi-Fi switch): `requestSegmentEnd` refuses while it is off, so no segment end is produced.
 */
object TakeoverSwitch {
    const val TAKEOVER_ENABLED = false

    @Volatile private var forced: Boolean? = null

    fun isOn(): Boolean = forced ?: TAKEOVER_ENABLED

    /** Tests of the takeover code force it on (it must keep being tested for 2.5.3); [HandoffReceiver.resetTakeoverForTest] puts it back. */
    internal fun forceForTest(on: Boolean?) { forced = on }
}
