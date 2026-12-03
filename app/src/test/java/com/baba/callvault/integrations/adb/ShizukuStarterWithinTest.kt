/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** N2-044: a starter is run only from inside the proven install dir (the squatter and the update race). */
class ShizukuStarterWithinTest {

    private val realDir = "/data/app/~~A==/moe.shizuku.privileged.api-B=="
    private val realApk = "$realDir/base.apk"
    private val squatDir = "/data/app/~~Z==/com.squat.app-Y=="

    @Test
    fun `the install dir is the apk's parent, with or without the pm prefix`() {
        assertEquals(realDir, ShizukuStarterPaths.installDirOf(realApk))
        assertEquals(realDir, ShizukuStarterPaths.installDirOf("package:$realApk"))
        assertNull(ShizukuStarterPaths.installDirOf(null))
        assertNull(ShizukuStarterPaths.installDirOf("base.apk"))
        assertNull(ShizukuStarterPaths.installDirOf(""))
    }

    @Test
    fun `starters of the real manager inside the proven dir are kept`() {
        val got = ShizukuStarterPaths.startersWithin(realDir, "$realDir/lib/arm64", realApk, listOf("arm64-v8a"))
        assertEquals(listOf("$realDir/lib/arm64/libshizuku.so"), got)
    }

    @Test
    fun `a squatter's starter is not inside the proven dir`() {
        val got = ShizukuStarterPaths.startersWithin(realDir, "$squatDir/lib/arm64", "$squatDir/base.apk", listOf("arm64-v8a"))
        assertTrue(got.isEmpty())
    }

    @Test
    fun `a native lib dir pointing elsewhere is dropped but the apk-derived one inside the dir stays`() {
        val got = ShizukuStarterPaths.startersWithin(realDir, "/data/local/tmp/lib", realApk, listOf("arm64-v8a"))
        assertEquals(listOf("$realDir/lib/arm64/libshizuku.so"), got)
    }

    @Test
    fun `a dir that only shares a prefix is not inside`() {
        assertFalse(ShizukuStarterPaths.isUnder(realDir, "$realDir-evil/lib/arm64/libshizuku.so"))
        assertTrue(ShizukuStarterPaths.isUnder(realDir, "$realDir/lib/arm64/libshizuku.so"))
    }

    @Test
    fun `dot-dot segments never count as inside`() {
        assertFalse(ShizukuStarterPaths.isUnder(realDir, "$realDir/../evil/libshizuku.so"))
        assertFalse(ShizukuStarterPaths.isUnder(realDir, "$realDir/lib/../../x/libshizuku.so"))
        val got = ShizukuStarterPaths.startersWithin(realDir, "$realDir/../evil", null, emptyList())
        assertTrue(got.isEmpty())
    }

    @Test
    fun `the dir itself is not a starter path`() {
        assertFalse(ShizukuStarterPaths.isUnder(realDir, realDir))
        assertFalse(ShizukuStarterPaths.isUnder(realDir, "$realDir/"))
    }
}
