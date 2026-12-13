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
    private val telecom: Any? = AppStartBinderSender.telecomService()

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

        /**
         * `ITelecomService.isInCall(callingPackage[, featureId])` as the shell: any ongoing call, managed or SELF-MANAGED (AOSP 11 to 17,
         * `CallsManager.hasOngoingCalls` with CALL_FILTER_ALL). Null when absent or unreadable (a thrown SecurityException included).
         */
        fun inCall(service: Any?): Boolean? = call(service, "isInCall")

        /** `ITelecomService.isInManagedCall(callingPackage[, featureId])` as the shell; null when absent or unreadable (never `isInCall`). */
        fun managedUp(service: Any?, pkg: String = SHELL_PACKAGE): Boolean? = call(service, "isInManagedCall", pkg)

        /**
         * `isInManagedCall(pkg)` with the kind of failure kept (BabApps #569 r7, design D4): only a [SecurityException] from Telecom is
         * [ManagedAnswer.Refused], only a missing method is [ManagedAnswer.Missing]; no binder, a remote failure, any other throwable or a
         * null return is [ManagedAnswer.Transport] (it says nothing about the calling package). Never throws.
         */
        internal fun managedAnswer(service: Any?, pkg: String): ManagedAnswer {
            if (service == null) return ManagedAnswer.Transport("NoBinder")
            val m = try {
                service.javaClass.methods.firstOrNull { m -> m.name == "isInManagedCall" && m.parameterTypes.all { it == String::class.java } }
            } catch (t: Throwable) {
                return ManagedAnswer.Transport(t.javaClass.simpleName)
            }
            if (m == null) return ManagedAnswer.Missing
            return try {
                val v = m.invoke(service, *Array<Any?>(m.parameterTypes.size) { if (it == 0) pkg else null })
                if (v is Boolean) ManagedAnswer.Value(v) else ManagedAnswer.Transport("Null")
            } catch (e: java.lang.reflect.InvocationTargetException) {
                val cause = e.cause
                if (cause is SecurityException) ManagedAnswer.Refused else ManagedAnswer.Transport(cause?.javaClass?.simpleName ?: "Invoke")
            } catch (t: Throwable) {
                ManagedAnswer.Transport(t.javaClass.simpleName)
            }
        }

        /** The calling package every call-watch read passes; a root host needs `root` instead (see the direct capture's managed-call witness). */
        private const val SHELL_PACKAGE = "com.android.shell"

        private fun call(service: Any?, name: String, pkg: String = SHELL_PACKAGE): Boolean? = runCatching {
            val m = service?.javaClass?.methods?.firstOrNull { m -> m.name == name && m.parameterTypes.all { it == String::class.java } }
                ?: return@runCatching null
            m.invoke(service, *Array<Any?>(m.parameterTypes.size) { if (it == 0) pkg else null }) as? Boolean
        }.getOrNull()
    }
}

/** What one `isInManagedCall` call answered (design D4): a value, an explicit refusal of the calling package, no such method, or a transport failure. */
internal sealed class ManagedAnswer {
    class Value(val value: Boolean) : ManagedAnswer()
    object Refused : ManagedAnswer()
    object Missing : ManagedAnswer()

    /** [kind]: the class simple name of the failure (or `NoBinder`, `Null`), for the count in the witness line. */
    class Transport(val kind: String) : ManagedAnswer()
}
