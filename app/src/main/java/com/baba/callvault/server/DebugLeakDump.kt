/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

/**
 * A debug-build-only way for the test harness to make the recorder leak a started capture, to prove that a stuck
 * microphone is released in place (GitHub #92). A release build answers null to this key and runs nothing.
 *
 * Reached over the existing diagnosticDump call, so there is no extra binder method; the app side of it is a receiver
 * that exists only in the debug source set.
 */
internal object DebugLeakDump {
    const val KEY = "debug_leak_capture"

    fun handle(key: String, isDebugBuild: Boolean, leak: () -> String): String? {
        if (!isDebugBuild || key != KEY) return null
        return runCatching(leak).getOrElse { "leak failed: ${it.javaClass.simpleName}: ${it.message}" }
    }
}
