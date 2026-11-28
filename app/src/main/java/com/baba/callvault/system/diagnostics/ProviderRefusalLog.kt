/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.system.diagnostics

import android.content.Context
import com.baba.callvault.server.ProviderRefusals

/**
 * The always-on line for a call [com.baba.callvault.server.RecorderBinderProvider] refused (W3-G13 §2.4, N2-094). App side
 * only: the provider runs in the app process. Words and a count: never the caller's uid or the method string it sent.
 */
object ProviderRefusalLog {

    fun record(context: Context, decision: ProviderRefusals.Decision) {
        when (decision) {
            is ProviderRefusals.Decision.Line -> refused(context, decision.callerClass, decision.knownMethod, decision.count)
            ProviderRefusals.Decision.MoreCallers -> CallEndLog.record(context, "recorder provider: more refused callers")
            ProviderRefusals.Decision.Quiet -> Unit
        }
    }

    private fun refused(context: Context, callerClass: ProviderRefusals.CallerClass, knownMethod: Boolean, count: Int) {
        val who = if (callerClass == ProviderRefusals.CallerClass.ROOT) "root" else if (callerClass == ProviderRefusals.CallerClass.SHELL) "shell" else "another app"
        val kind = if (knownMethod) "known" else "unknown"
        CallEndLog.record(context, "recorder provider: refused a call from $who ($kind method) ×$count")
    }
}
