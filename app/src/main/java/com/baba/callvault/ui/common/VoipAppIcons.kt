/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines
import java.util.concurrent.ConcurrentHashMap

/**
 * Icons for the app a VoIP recording came from, loaded from the **installed app itself**.
 *
 * Deliberately not bundled artwork: WhatsApp, Signal and Telegram logos are trademarks, and shipping
 * them in a FOSS app is a licensing problem we do not need. Reading the icon the user already has
 * installed avoids that entirely, and stays correct when an app rebrands.
 *
 * VoIP recordings carry the app's *label* in their filename rather than its package (the daemon cannot
 * resolve a label — that needs a Context it must not obtain), so the label is matched back to an
 * installed package once and cached. Both the label→package map and the decoded icons are cached
 * because this is consulted while scrolling a list.
 */
object VoipAppIcons {
    private const val TAG = "CV:VoipIcons"
    private const val ICON_PX = 96

    private val iconCache = ConcurrentHashMap<String, ImageBitmap>()
    private val labels = LabelMapCache(SystemClock::elapsedRealtime)
    private var packageSequence = 0

    /** An icon already decoded for [label], or null; no I/O and no lock, so a composition on the main thread may call it to avoid a flicker. */
    fun peek(label: String): ImageBitmap? = iconCache[label.lowercase()]

    /**
     * The installed app's icon for [label] (e.g. "WhatsApp"), or null if it can't be resolved.
     *
     * Off the main thread only (N2-119): the first call walks the installed packages, and a decode reads the app's icon. The label map
     * is rebuilt only when a package changed or the app's language did, never because time passed. Only that map work holds a lock
     * ([LabelMapCache]'s own); the icon decode runs outside it, and [peek] never waits for either.
     */
    fun iconFor(context: Context, label: String): ImageBitmap? {
        val key = label.lowercase()
        val pkg = resolvePackage(context, key) ?: return null
        val pm = context.packageManager
        iconCache[key]?.let { return it }
        return runCatching { pm.getApplicationIcon(pkg).toBitmap(ICON_PX, ICON_PX).asImageBitmap() }
            .onFailure { AppLogger.d(TAG, "An app icon could not be read (${it.javaClass.simpleName})") }
            .getOrNull()
            ?.also { iconCache[key] = it }
    }

    /** The installed package an app call's [label] resolves to, or null (the app is gone). Matched without regard to case; the
     *  label map is rebuilt only when a package or the language changed (N2-119). Used by the freeze-window judge (G09-A). */
    @Synchronized
    fun packageFor(context: Context, label: String): String? = resolvePackage(context, label.lowercase())

    private fun resolvePackage(context: Context, key: String): String? {
        val pm = context.packageManager
        val locale = context.resources.configuration.locales.toLanguageTags()
        return labels.packageFor(
            label = key,
            locale = locale,
            onRebuild = iconCache::clear,
            packagesChanged = {
                // Runs inside the map cache's lock, so the sequence is read and moved by one thread at a time.
                val changed = pm.getChangedPackages(packageSequence)
                if (changed != null) packageSequence = changed.sequenceNumber
                changed != null
            },
            onBuildFailed = { AppLogger.w(TAG, SafeLine.of(UiLines.VOIP_ICON_LABELS_FAILED, Arg.failure(it)).render()) },
            build = {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0).associateBy(
                    { pm.getApplicationLabel(it).toString().lowercase() },
                    { it.packageName },
                )
            },
        )
    }

    /** Drops the caches, e.g. after an app is installed or removed. */
    fun invalidate() {
        iconCache.clear()
        labels.invalidate()
    }
}

/**
 * The label to package map of the installed apps, and when to rebuild it (G11 §3.5, N2-119, L5).
 *
 * | Label | Changed since the build (packages or language)? | Result |
 * |---|---|---|
 * | in the map | any | its package |
 * | missing | no | null from the cached map, no scan |
 * | missing | yes | one rebuild, then the answer |
 * | the change probe throws | | treated as changed, at most once per [THROW_BACKOFF_MS] |
 *
 * Labels are language-dependent, so a language change rebuilds the map though no package changed.
 */
internal class LabelMapCache(private val nowMs: () -> Long) {
    private var map: Map<String, String>? = null
    private var builtLocale: String? = null
    private var lastThrowAtMs: Long? = null
    private var lastBuildFailAtMs: Long? = null

    /** How many times the map was built; tests count it. */
    var rebuilds: Int = 0
        private set

    /**
     * @param onRebuild told just before a rebuild, so a cache keyed by the old labels is dropped with the map.
     * @param packagesChanged whether any package changed since the last build; may throw.
     * @param build the label to package map of the installed apps; a throw leaves no map (unknown, never "no apps"), is passed to
     *   [onBuildFailed], and is tried again at most once per [THROW_BACKOFF_MS].
     */
    @Synchronized
    fun packageFor(
        label: String,
        locale: String,
        onRebuild: () -> Unit,
        packagesChanged: () -> Boolean,
        build: () -> Map<String, String>,
        onBuildFailed: (RuntimeException) -> Unit = {},
    ): String? {
        // The probe always runs, so its baseline (the package sequence) is taken at the first build too.
        val probed = try {
            packagesChanged()
        } catch (e: RuntimeException) {
            val now = nowMs()
            val last = lastThrowAtMs
            (last == null || now - last >= THROW_BACKOFF_MS).also { if (it) lastThrowAtMs = now }
        }
        val failedAt = lastBuildFailAtMs
        val backingOff = map == null && failedAt != null && nowMs() - failedAt < THROW_BACKOFF_MS
        val changed = probed || map == null || builtLocale != locale
        if (changed && !backingOff) {
            onRebuild()
            try {
                map = build()
                builtLocale = locale
                lastBuildFailAtMs = null
            } catch (e: RuntimeException) {
                map = null
                lastBuildFailAtMs = nowMs()
                onBuildFailed(e)
            }
            rebuilds++
        }
        return map?.get(label)
    }

    @Synchronized
    fun invalidate() {
        map = null
        lastBuildFailAtMs = null
    }

    companion object {
        /** When the change probe keeps throwing, the map is rebuilt at most this often. */
        const val THROW_BACKOFF_MS = 30_000L
    }
}
