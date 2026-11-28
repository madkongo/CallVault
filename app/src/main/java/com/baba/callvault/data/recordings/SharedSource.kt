/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import com.baba.callvault.data.recordings.SharedAudio.SourceKind
import com.baba.callvault.system.diagnostics.CallEndLog

/**
 * Whose rights a shared `EXTRA_STREAM` would be read with (W3-G13 §2.6, N2-152; r1 security M4).
 *
 * | Scheme | Provider | Kind |
 * |---|---|---|
 * | `content` | one of our own authorities | not another app's file |
 * | `content` | its read permission (or a matching path permission) is one CallVault holds | not another app's file: we would read it with our own rights |
 * | `content` | a read permission CallVault does not hold | another app's file: only the sender's grant opens it |
 * | `content` | no read permission (exported, or a FileProvider opened by grant) | another app's file: the sender can read it too |
 * | `content` | not resolvable (its package is not visible to us) | another app's file: only a grant opens it (PIN-7) |
 * | `content` | the lookup throws | not another app's file; always-on line `share import: provider unreadable` |
 * | `file`, `android.resource`, anything else, none | — | not another app's file |
 *
 * Limits, stated (r2 M4 residual, general r1 L4):
 * - MediaStore checks the CALLER's uid in its code, not with a manifest permission, so a sender can have another app's
 *   audio from MediaStore imported into CallVault's folder. It cannot read it back from there (the folder is the user's,
 *   reached by CallVault's grant), so nothing is disclosed to the sender.
 * - `file://` is refused, which drops shares from old file managers that pass shared-storage paths; the in-app picker still
 *   reaches those files.
 */
object SharedSource {

    /** A provider's read guards, as [kindOf] needs them. */
    data class ProviderFacts(val packageName: String, val readPermission: String?, val matchingPathReadPermissions: List<String>)

    /** What [classify] asks of the platform. Each call may throw; a throw is an unreadable provider. */
    interface Lookup {
        fun ownAuthorities(): Set<String>
        /** The provider of [authority], or null when it is not resolvable (not visible to us). */
        fun provider(authority: String, path: String): ProviderFacts?
        fun holds(permission: String): Boolean
    }

    /** The outcome, and whether the lookup failed (for the always-on line). */
    data class Classified(val kind: SourceKind, val lookupFailed: Boolean = false)

    fun classify(scheme: String?, authority: String?, path: String, lookup: Lookup): Classified {
        if (scheme?.lowercase() != ContentResolver.SCHEME_CONTENT || authority.isNullOrEmpty()) return Classified(SourceKind.NOT_ANOTHER_APPS_FILE)
        return try {
            if (authority in lookup.ownAuthorities()) return Classified(SourceKind.NOT_ANOTHER_APPS_FILE)
            val facts = lookup.provider(authority, path) ?: return Classified(SourceKind.ANOTHER_APPS_FILE)
            val guards = listOfNotNull(facts.readPermission) + facts.matchingPathReadPermissions
            if (guards.any { lookup.holds(it) }) Classified(SourceKind.NOT_ANOTHER_APPS_FILE) else Classified(SourceKind.ANOTHER_APPS_FILE)
        } catch (e: Exception) {
            // Unknown keeps nothing open: a provider we could not read is refused, and told.
            Classified(SourceKind.NOT_ANOTHER_APPS_FILE, lookupFailed = true)
        }
    }

    /** [uri]'s kind on this phone. Blocking (the package manager): call it off the main thread. */
    fun kindOf(context: Context, uri: Uri): SourceKind {
        val result = classify(uri.scheme, uri.authority, uri.path.orEmpty(), PlatformLookup(context))
        if (result.lookupFailed) CallEndLog.record(context, "share import: provider unreadable")
        return result.kind
    }

    private class PlatformLookup(private val context: Context) : Lookup {
        private val pm: PackageManager = context.packageManager

        override fun ownAuthorities(): Set<String> {
            @Suppress("DEPRECATION")
            val info = pm.getPackageInfo(context.packageName, PackageManager.GET_PROVIDERS)
            return info.providers.orEmpty().flatMap { it.authority.orEmpty().split(';') }.filter { it.isNotEmpty() }.toSet()
        }

        override fun provider(authority: String, path: String): ProviderFacts? {
            @Suppress("DEPRECATION")
            val info = pm.resolveContentProvider(authority, 0) ?: return null
            val paths = info.pathPermissions.orEmpty().filter { it.match(path) }.mapNotNull { it.readPermission }
            return ProviderFacts(info.packageName, info.readPermission, paths)
        }

        override fun holds(permission: String): Boolean = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }
}
