/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

import com.baba.callvault.server.AppStartBinderSender

/**
 * The two carrier reads of the end rule (design §5.5, r4 M2): the audio mode and Telecom's "a call is up" flag, through the recorder's
 * existing probes (Telecom's isInCall leaves self-managed VoIP calls out). Each is null when it cannot be read, never "up".
 */
class CarrierSignals {
    private val audio = AppStartBinderSender.AudioProbe()
    private val telecom = AppStartBinderSender.TelecomProbe()

    fun mode(): Int? = audio.mode()

    fun telecomUp(): Boolean? = telecom.isInCall()
}
