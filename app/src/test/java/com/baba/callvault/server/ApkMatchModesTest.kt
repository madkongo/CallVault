/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G12-B2 W (BabApps #484, design W3-G12B2 §5.3 ApkMatchModesTest): RecorderDiagnostics trusts a host's text only when
 * `hostApkPath()` equals the installed `applicationInfo.sourceDir`. So BOTH hosts must report exactly the path the app gave
 * them: the standalone app_process host (launched with `sourceDir` on its classpath and as its first argument) and the
 * Shizuku user service (built from `context.applicationInfo.sourceDir`). A host that reported an extracted copy would never
 * be trusted: safe, but its lines would be lost, so this pins the sources. The emulator run in both modes is the coordinator's.
 */
class ApkMatchModesTest {

    private fun source(name: String): String {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        return File(root, "com/baba/callvault/server/$name").readText()
    }

    @Test
    fun theHostReportsTheExactPathItWasGiven() {
        assertTrue(source("RecorderServiceImpl.kt").contains("override fun hostApkPath(): String = apkPath"))
        assertTrue("the standalone host hands its first argument to the service", source("RecorderServer.kt").contains("RecorderServiceImpl(apkPath)"))
    }

    @Test
    fun theStandaloneLaunchPassesTheInstalledSourceDir() {
        assertTrue(source("RecorderServerLauncher.kt").contains("val apk = context.applicationInfo.sourceDir"))
        assertTrue(source("RecorderServerLauncher.kt").contains("launchWithAttempts(context, launch, apk,"))
    }

    @Test
    fun theShizukuServiceIsBuiltFromTheInstalledSourceDir() {
        assertTrue(source("RecorderUserService.kt").contains("constructor(context: Context) : super(context.applicationInfo.sourceDir)"))
    }

    @Test
    fun theInstalledPathTheAppComparesWithIsTheSameField() {
        assertTrue(source("RecorderBinderProvider.kt").contains("installedApkPath = ctx.applicationInfo.sourceDir"))
    }
}
