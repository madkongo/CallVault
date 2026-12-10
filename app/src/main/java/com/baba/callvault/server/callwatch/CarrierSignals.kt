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
 * The two carrier reads of the end rule (design §5.5, r4 M2): the audio mode and Telecom's MANAGED-call state (review H5). Telecom's
 * `isInCall` also counts self-managed VoIP calls (a WhatsApp call right after the carrier call), so it is read only to log `voip_seen`, never
 * as "up". Each read is null when it cannot be read, never "up".
 */
class CarrierSignals {
    private val audio = AppStartBinderSender.AudioProbe()
    private val telecom: Any? = runCatching {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "telecom") as? android.os.IBinder
        binder?.let { Class.forName("com.android.internal.telecom.ITelecomService\$Stub").getMethod("asInterface", android.os.IBinder::class.java).invoke(null, it) }
    }.getOrNull()

    fun mode(): Int? = audio.mode()

    /** A managed (carrier) call is up; null = unreadable. */
    fun telecomUp(): Boolean? = managedUp(telecom)

    /** One poll's carrier reads; [telecomUp] null = unreadable. */
    data class Reading(val mode: Int?, val telecomUp: Boolean?, val voipCall: Boolean)

    /**
     * One poll's reads in one go (fix round 2, rv-callwatch-fix1 §7(b)): the managed-call read is taken once and used for both the end rule
     * and the VoIP log, and it comes FIRST. Telecom `isInCall` is read only when no managed call is up ([withVoip]: only while ENDING), so a
     * managed call torn down between two reads can never look like a VoIP call (`voip_seen`, logged only).
     */
    fun read(withVoip: Boolean): Reading {
        val managed = managedUp(telecom)
        return Reading(audio.mode(), managed, withVoip && voipOf(managed) { call(telecom, "isInCall") })
    }

    companion object {
        /** A VoIP call: Telecom has a call up and it is not a managed one. [isInCall] is read only after [managed] said no managed call. */
        fun voipOf(managed: Boolean?, isInCall: () -> Boolean?): Boolean = managed == false && isInCall() == true

        /** `ITelecomService.isInManagedCall(callingPackage[, featureId])` as the shell; null when absent or unreadable (never `isInCall`). */
        fun managedUp(service: Any?): Boolean? = call(service, "isInManagedCall")

        private fun call(service: Any?, name: String): Boolean? = runCatching {
            val m = service?.javaClass?.methods?.firstOrNull { m -> m.name == name && m.parameterTypes.all { it == String::class.java } }
                ?: return@runCatching null
            m.invoke(service, *Array<Any?>(m.parameterTypes.size) { if (it == 0) "com.android.shell" else null }) as? Boolean
        }.getOrNull()
    }
}
