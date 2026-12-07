/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.lang.reflect.Method

/** The answer to "does this uid hold this permission": the failures are named, never folded into "denied" (BabApps #523). */
internal enum class PermAnswer { GRANTED, DENIED, NO_BINDER, NO_METHOD, THREW }

/** The package facts the recorder reads (W3-G13 §3.2, §3.3). Null from any read means unreadable, never "no". */
internal interface PackageReads {
    /** The packages a uid owns. */
    fun packagesForUid(uid: Int): Array<String>?

    /** Whether [uid] holds [permission] (BabApps #523, a log line only). */
    fun uidPermission(permission: String, uid: Int): PermAnswer = PermAnswer.NO_METHOD

    /** The package that owns the provider [authority], and its uid. */
    fun providerOwner(authority: String): ProviderOwner?

    /** The installed base APK path of the package that owns the provider [authority] (`applicationInfo.sourceDir`); null = unreadable. */
    fun providerSourceDir(authority: String): String? = null

    /** The SHA-256 hashes (lower-case hex) of a package's signing certificates. */
    fun signerHashes(packageName: String): List<String>?

    data class ProviderOwner(val packageName: String, val uid: Int)
}

/**
 * [PackageReads] over the platform's `IPackageManager` binder (BabApps #486 round 1, finding 1). It never touches `ActivityThread`: in a shell or root
 * recorder `systemMain` makes the process claim package "android" under uid 2000, and every record track is then refused (see VoipAudioPolicy,
 * ShellAttribution). The binder comes from `AppGlobals.getPackageManager()`, as AudioAttribution already reads `AppGlobals`. Reflection throughout
 * (hidden APIs); the flag argument is a `long` from Android 13 and an `int` before, so each call builds its arguments from the method's own parameter types.
 *
 * The APK-archive certificate is not read here (that read needs a Context-bound PackageManager): it is "unreadable", and the delivery table
 * falls to its APK-presence rule, as it does for any unreadable read.
 */
internal class ReflectedPackageManager(private val pm: Any) : PackageReads {

    override fun packagesForUid(uid: Int): Array<String>? = runCatching {
        @Suppress("UNCHECKED_CAST")
        method("getPackagesForUid", 1).invoke(pm, uid) as? Array<String>
    }.getOrNull()

    override fun uidPermission(permission: String, uid: Int): PermAnswer {
        val m = try { method("checkUidPermission", 2) } catch (e: NoSuchMethodException) { return PermAnswer.NO_METHOD }
        return try {
            when (m.invoke(pm, permission, uid) as? Int) {
                null -> PermAnswer.THREW
                PERMISSION_GRANTED -> PermAnswer.GRANTED
                else -> PermAnswer.DENIED
            }
        } catch (e: Exception) { PermAnswer.THREW }
    }

    override fun providerOwner(authority: String): PackageReads.ProviderOwner? = runCatching {
        val m = method("resolveContentProvider", 3)
        val info = m.invoke(pm, authority, flags(m, 0L), USER_OWNER) as? android.content.pm.ProviderInfo
        val pkg = info?.packageName ?: return@runCatching null
        PackageReads.ProviderOwner(pkg, info.applicationInfo?.uid ?: return@runCatching null)
    }.getOrNull()

    override fun providerSourceDir(authority: String): String? = runCatching {
        val m = method("resolveContentProvider", 3)
        (m.invoke(pm, authority, flags(m, 0L), USER_OWNER) as? android.content.pm.ProviderInfo)?.applicationInfo?.sourceDir?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    override fun signerHashes(packageName: String): List<String>? = runCatching {
        val m = method("getPackageInfo", 3)
        val info = m.invoke(pm, packageName, flags(m, GET_SIGNING_CERTIFICATES.toLong()), USER_OWNER) as? android.content.pm.PackageInfo
        val signers = info?.signingInfo?.apkContentsSigners ?: return@runCatching null
        SigningCert.hashesOf(signers.map { it.toByteArray() })
    }.getOrNull()

    private fun method(name: String, params: Int): Method =
        pm.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.size == params }
            ?: throw NoSuchMethodException("IPackageManager.$name/$params")

    /** The flags argument (the second parameter of both calls) in the type the platform declares: `long` on Android 13+, `int` before. */
    private fun flags(m: Method, value: Long): Any = if (m.parameterTypes[1] == java.lang.Long.TYPE) value else value.toInt()

    companion object {
        private const val USER_OWNER = 0
        private const val PERMISSION_GRANTED = 0
        private const val GET_SIGNING_CERTIFICATES = 0x08000000

        /** The system's package manager binder, or null when this process cannot reach it. Never creates an activity thread. */
        fun system(): ReflectedPackageManager? = runCatching {
            Class.forName("android.app.AppGlobals").getMethod("getPackageManager").invoke(null)?.let { ReflectedPackageManager(it) }
        }.getOrNull()
    }
}

/** The recorder's one package-read source, made on first use. */
internal object SystemPackageReads : PackageReads {
    private val system: ReflectedPackageManager? by lazy { ReflectedPackageManager.system() }

    override fun packagesForUid(uid: Int): Array<String>? = system?.packagesForUid(uid)
    override fun uidPermission(permission: String, uid: Int): PermAnswer = system?.uidPermission(permission, uid) ?: PermAnswer.NO_BINDER
    override fun providerOwner(authority: String): PackageReads.ProviderOwner? = system?.providerOwner(authority)
    override fun providerSourceDir(authority: String): String? = system?.providerSourceDir(authority)
    override fun signerHashes(packageName: String): List<String>? = system?.signerHashes(packageName)
}
