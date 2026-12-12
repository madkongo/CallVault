/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.onboarding

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import java.util.concurrent.ConcurrentHashMap

/** A permission the setup asked for that can be taken away later. [required] is whether recording stops without it (design W3-G08 R9). */
enum class SetupItem(val required: Boolean) { PHONE(true), CALL_LOG(false), CONTACTS(false) }

/**
 * What the setup asked for that is off now (N2-020, design W3-G08 §2.1): the ONE reader that 4720, the Home card, the risk notice and the profile line
 * all ask, so they cannot disagree. Pure of side effects except one always-on line per unreadable input and process.
 *
 * - [required] is `true` only for a PROVEN denial of the Phone permission while phone-call recording is on and recording is ACTIVE. A stopped app is
 *   left alone (the user stopped it), phone calls switched off is the user's choice, and every unreadable input is `null`: nobody is told, nothing
 *   is cleared.
 * - [optional] lists the Call log (phone calls on) and Contacts items found denied; an item whose read failed is left out.
 */
object SetupItemsOff {

    /**
     * [phoneOff]: null = unknown. [optionalOff]: only items proven denied, in a fixed order. [optionalGranted]: only optional items proven
     * granted (G08-B: a dismissal of an item that is granted again is cleared); an item whose read failed, or that was not asked, is in neither.
     */
    data class Reading(val phoneOff: Boolean?, val optionalOff: List<SetupItem>, val optionalGranted: Set<SetupItem> = emptySet())

    /** What a read can fail on, as closed words for the always-on line (no names, no numbers). */
    internal enum class ReadKind { SETUP_FLAG, PHONE_CALLS_SWITCH, RECORDING_STATE, PHONE, CALL_LOG, CONTACTS, OPTIONAL_DISMISSALS }

    /** The five inputs, each of which may throw (a preference file that cannot be read, a dead package manager). */
    internal interface Source {
        fun setupDone(): Boolean
        fun phoneCallsOn(): Boolean
        fun recording(): RecordingState
        fun granted(item: SetupItem): Boolean
    }

    private class RealSource(private val context: Context) : Source {
        private val prefs by lazy { AppPreferences(context) }
        override fun setupDone() = prefs.isWizardCompleted()
        override fun phoneCallsOn() = prefs.isCarrierRecordingEnabled()
        override fun recording() = prefs.getRecordingState()
        override fun granted(item: SetupItem) = when (item) {
            SetupItem.PHONE -> PermissionChecks.hasPhoneStatePermission(context)
            SetupItem.CALL_LOG -> PermissionChecks.hasCallLogPermission(context)
            SetupItem.CONTACTS -> PermissionChecks.hasContactsPermission(context)
        }
    }

    private val toldKinds: MutableSet<ReadKind> = ConcurrentHashMap.newKeySet()

    /** The table T1 as a pure function; [granted] is asked only when its answer can matter. */
    internal fun judge(
        setupDone: Boolean?, phoneCallsOn: Boolean?, recording: RecordingState?, granted: (SetupItem) -> Boolean?,
    ): Reading? {
        if (setupDone == null) return null
        if (!setupDone) return Reading(phoneOff = false, optionalOff = emptyList())
        val phoneOff: Boolean? = when {
            phoneCallsOn == null -> null
            !phoneCallsOn -> false
            recording == null -> null
            !recording.isRecordingAllowed -> false
            else -> granted(SetupItem.PHONE)?.not()
        }
        val callLog = if (phoneCallsOn == true) granted(SetupItem.CALL_LOG) else null
        val contacts = granted(SetupItem.CONTACTS)
        val optional = buildList {
            if (callLog == false) add(SetupItem.CALL_LOG)
            if (contacts == false) add(SetupItem.CONTACTS)
        }
        val optionalGranted = buildSet {
            if (callLog == true) add(SetupItem.CALL_LOG)
            if (contacts == true) add(SetupItem.CONTACTS)
        }
        return Reading(phoneOff, optional, optionalGranted)
    }

    internal fun read(context: Context, source: Source): Reading? {
        fun <T : Any> safely(kind: ReadKind, block: () -> T): T? = try {
            block()
        } catch (t: Exception) {
            tellOnce(context, kind, t)
            null
        }
        val setupDone = safely(ReadKind.SETUP_FLAG) { source.setupDone() }
        // Nothing else is read before setup is done: nothing can be "lost" yet.
        if (setupDone != true) return judge(setupDone, null, null) { null }
        return judge(
            setupDone = true,
            phoneCallsOn = safely(ReadKind.PHONE_CALLS_SWITCH) { source.phoneCallsOn() },
            recording = safely(ReadKind.RECORDING_STATE) { source.recording() },
        ) { item -> safely(kindOf(item)) { source.granted(item) } }
    }

    fun read(context: Context): Reading? = read(context, RealSource(context))

    /** True only for a proven lost Phone permission; null when unknown. */
    fun required(context: Context): Boolean? = read(context)?.phoneOff

    /** The optional items proven denied; null when setup state is unreadable. */
    fun optional(context: Context): List<SetupItem>? = read(context)?.optionalOff

    private fun kindOf(item: SetupItem) = when (item) {
        SetupItem.PHONE -> ReadKind.PHONE
        SetupItem.CALL_LOG -> ReadKind.CALL_LOG
        SetupItem.CONTACTS -> ReadKind.CONTACTS
    }

    /** One line per input and process: the read's name and the failure's class, never a message (a stuck read would otherwise repeat each tick). */
    private fun tellOnce(context: Context, kind: ReadKind, t: Throwable) {
        if (!toldKinds.add(kind)) return
        UsbDebuggingEvents.record(context, SafeLine.of(SystemLines.SETUP_ITEM_READ_FAILED, Arg.code(kind), Arg.cls(t)))
    }

    /** The optional card's dismissal store could not be read (G08-B): said once per process, like the other reads. */
    internal fun tellDismissalsUnreadable(context: Context, t: Throwable) = tellOnce(context, ReadKind.OPTIONAL_DISMISSALS, t)

    internal fun forgetForTest() = toldKinds.clear()
}
