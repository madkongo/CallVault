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
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallEndLines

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
 * | `content` | an authority with a user id (`0@com.android.contacts`) | classified by the bare authority after the user id |
 * | `content` | an authority with any other `@`, or one that is not a plain name | not another app's file (fail closed) |
 *
 * The user id (security r1 HIGH-1): `ContentResolver` strips a leading `<userId>@` from the authority and opens the provider
 * under the bare name, so `content://0@com.android.contacts/…` would open the contacts with CallVault's own rights while the
 * package manager knows no provider called `0@com.android.contacts`. So the user id is taken off before anything is looked
 * up, and an authority that still holds an `@` (the platform takes the LAST one), or holds anything but letters, digits,
 * `.`, `_` and `-`, is refused: we classify only what we can name exactly as the platform will.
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
        val bare = bareAuthority(authority) ?: return Classified(SourceKind.NOT_ANOTHER_APPS_FILE)
        return try {
            if (bare in lookup.ownAuthorities()) return Classified(SourceKind.NOT_ANOTHER_APPS_FILE)
            val facts = lookup.provider(bare, path) ?: return Classified(SourceKind.ANOTHER_APPS_FILE)
            val guards = listOfNotNull(facts.readPermission) + facts.matchingPathReadPermissions
            if (guards.any { lookup.holds(it) }) Classified(SourceKind.NOT_ANOTHER_APPS_FILE) else Classified(SourceKind.ANOTHER_APPS_FILE)
        } catch (e: Exception) {
            // Unknown keeps nothing open: a provider we could not read is refused, and told.
            Classified(SourceKind.NOT_ANOTHER_APPS_FILE, lookupFailed = true)
        }
    }

    /**
     * [authority] without a leading `<userId>@` (decimal digits only), or null when what is left is not one plain provider
     * name: empty, another `@`, or any character outside letters, digits, `.`, `_` and `-` (fail closed).
     */
    internal fun bareAuthority(authority: String): String? {
        val at = authority.indexOf('@')
        val bare = if (at < 0) {
            authority
        } else {
            val userId = authority.substring(0, at)
            if (userId.isEmpty() || userId.length > MAX_USER_ID_DIGITS || !userId.all { it in '0'..'9' }) return null
            authority.substring(at + 1)
        }
        if (bare.isEmpty() || !bare.all { (it.isLetterOrDigit() && it.code < ASCII_END) || it in NAME_PUNCTUATION }) return null
        return bare
    }

    /** A user id is an Int: at most 10 digits. */
    private const val MAX_USER_ID_DIGITS = 10
    private const val ASCII_END = 128
    private const val NAME_PUNCTUATION = "._-"

    /** [uri]'s kind on this phone. Blocking (the package manager): call it off the main thread. */
    fun kindOf(context: Context, uri: Uri): SourceKind {
        val result = classify(uri.scheme, uri.authority, uri.path.orEmpty(), PlatformLookup(context))
        if (result.lookupFailed) CallEndLog.record(context, SafeLine.of(CallEndLines.SHARE_IMPORT_PROVIDER_UNREADABLE))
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
