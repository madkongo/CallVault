/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.content.Context
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.LogSalt
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.Vocabulary
import com.baba.callvault.utils.safelog.templates.WriterLines
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The app's start of the safe-log API (BabApps #484, F0a r1 L5 carry, design W3-G12B2 §1.2): installs this install's log salt
 * and the framework vocabulary, once, at APP start only (the only caller is [AppLogger.init], which `CallVaultApplication`
 * runs in the main process). The recorder (app_process, the Shizuku user service) and the `:drive` process install neither,
 * by design: their keys print `k:?` and their skeletons print placeholders.
 *
 * - The salt is installed at once: the salt exists, [AppLogger.init] made it a line before.
 * - The vocabulary asset is read and hashed off the main thread. A hash that does not match, an asset that cannot be read and a
 *   second install are each SAID once on the shared always-on file (Q5, Q27: an unknown is logged), and skeletons then print
 *   placeholders only (the safe direction).
 * - The one call site of each install is held to guard-sites/SafeLogInstallSites.tsv; SafeLogStartTest runs the real start.
 */
object SafeLogStart {

    private const val ASSET = "safelog_vocabulary.txt"

    /** The vocabulary asset's bytes. Tests replace it with a tampered or unreadable one. */
    @Volatile internal var assetReader: (Context) -> ByteArray = { context -> context.assets.open(ASSET).use { it.readBytes() } }

    /** The background step the last [atAppStart] launched, for a test to wait on. */
    @Volatile internal var lastJob: Job? = null

    fun atAppStart(context: Context, scope: CoroutineScope) {
        LogSalt.install(AppLogger.logSaltOf(context))
        lastJob = scope.launch {
            installVocabulary(context)
            drainProblem(context)
        }
    }

    private fun installVocabulary(context: Context) {
        val vocabulary = try {
            Vocabulary.fromAsset(assetReader(context))
        } catch (e: Exception) {
            UsbDebuggingEvents.record(context, SafeLine.of(WriterLines.VOCABULARY_UNREADABLE, Arg.cls(e)))
            Vocabulary.EMPTY
        }
        Vocabulary.install(vocabulary)
    }

    /** Writes the vocabulary's one problem (a hash mismatch, a refused install), if it has one, to the shared always-on file. */
    fun drainProblem(context: Context) {
        val problem: SafeLine = Vocabulary.takeProblem() ?: return
        UsbDebuggingEvents.record(context, problem)
    }
}
