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

    /** The salt of this install, read at the app start. Tests replace it with a blank one. */
    @Volatile internal var saltReader: (Context) -> String = { context -> AppLogger.logSaltOf(context) }

    /** How many app starts found no salt to install (this process). */
    internal val saltFailures = java.util.concurrent.atomic.AtomicInteger()

    /** The salt failure is said once per process, however many starts find it. */
    private val saltSaid = java.util.concurrent.atomic.AtomicBoolean(false)

    internal fun resetForTest() {
        saltFailures.set(0)
        saltSaid.set(false)
    }

    fun atAppStart(context: Context, scope: CoroutineScope) {
        installSalt(context)
        lastJob = scope.launch {
            installVocabulary(context)
            drainProblem(context)
        }
    }

    /**
     * A blank salt (unreadable preferences) leaves every key printing `k:?`, the safe direction, but silently (Q5): it is counted,
     * and said once on the shared always-on file. A salt that is already installed (a second start) is not a failure.
     */
    private fun installSalt(context: Context) {
        val salt = saltReader(context)
        if (LogSalt.install(salt) || salt.isNotBlank()) return
        saltFailures.incrementAndGet()
        if (saltSaid.compareAndSet(false, true)) UsbDebuggingEvents.record(context, SafeLine.of(WriterLines.LOG_SALT_NOT_INSTALLED))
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
