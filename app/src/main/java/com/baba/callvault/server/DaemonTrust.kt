/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.io.File

/**
 * What the recorder process knows of its own launch (W3-G13 §3.1, §3.3, §17.1): the app's install secret and certificate hash, passed
 * on the launch stream into this process's environment (never a command line), or the marker that ADB passed none.
 *
 * The values are read once at start, removed from the environment ([scrub]) and kept in memory. A successor inherits them
 * explicitly ([SuccessorSpawn]); every other child starts through [ChildEnv] without them. `/proc/<pid>/environ` still shows the
 * launch values to uid 2000 and root (unsetenv does not wipe them): the limit stated in [RecorderBinderProvider].
 */
internal object DaemonTrust {
    const val ENV_SECRET = "CV_IS"
    const val ENV_CERT = "CV_CERT"
    const val ENV_UNPROVEN = "CV_IS_UNPROVEN"

    /** [secret] and [certHash] are null when absent or damaged; [unproven] is the fallback launch (ADB passed no key). */
    data class Launch(val secret: String?, val certHash: String?, val unproven: Boolean) {
        /** A 2.5.2 recorder with neither a secret nor the fallback marker is a failed read, never "an older build": it must not deliver. */
        val mustExit: Boolean get() = secret == null && !unproven
    }

    @Volatile
    var current: Launch = Launch(null, null, false)
        private set

    fun read(env: (String) -> String?): Launch = Launch(
        secret = env(ENV_SECRET)?.takeIf { SecretText.isWellFormed(it) },
        certHash = env(ENV_CERT)?.takeIf { SecretText.isCertHash(it) },
        unproven = env(ENV_UNPROVEN) == "1",
    )

    fun install(launch: Launch) {
        current = launch
    }

    /** Removes the three keys from the native environment, so a native fork inherits none of them. */
    fun scrub(unset: (String) -> Unit) {
        unset(ENV_SECRET); unset(ENV_CERT); unset(ENV_UNPROVEN)
    }

    /** This process's start time in clock ticks (field 22 of its own stat), sent with every delivery as the record's second proof. */
    fun ownStartTicks(readStat: () -> String? = { runCatching { File("/proc/self/stat").readText() }.getOrNull() }): Long? =
        StartTicks.parse(readStat())

    internal fun forgetForTest() {
        current = Launch(null, null, false)
    }
}

/**
 * Every child this recorder starts goes through here (W3-G13 §16.3): the launch secret and certificate are removed from the child's
 * environment. Only [SuccessorSpawn] puts them back, on purpose. `ChildEnvGuardTest` holds that no `ProcessBuilder(` or
 * `Runtime.getRuntime().exec` under server/ skips it.
 */
internal object ChildEnv {
    fun of(builder: ProcessBuilder): ProcessBuilder {
        val env = builder.environment()
        env.remove(DaemonTrust.ENV_SECRET)
        env.remove(DaemonTrust.ENV_CERT)
        env.remove(DaemonTrust.ENV_UNPROVEN)
        return builder
    }

    /** The successor's environment: the same trust as this recorder, passed on explicitly. */
    fun forSuccessor(builder: ProcessBuilder, launch: DaemonTrust.Launch): ProcessBuilder {
        of(builder)
        val env = builder.environment()
        launch.secret?.let { env[DaemonTrust.ENV_SECRET] = it }
        launch.certHash?.let { env[DaemonTrust.ENV_CERT] = it }
        if (launch.unproven) env[DaemonTrust.ENV_UNPROVEN] = "1"
        return builder
    }
}
