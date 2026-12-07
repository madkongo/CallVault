/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
/** The reflection over `IPackageManager` builds its arguments from the platform's own parameter types: long flags (Android 13+) and int flags (before). */
class ReflectedPackageManagerTest {

    /** Android 13+ shape. */
    class FakeLong {
        var lastFlags: Any? = null
        fun getPackagesForUid(uid: Int): Array<String> = arrayOf("p$uid")
        fun checkUidPermission(permission: String, uid: Int): Int = if (permission == "granted.perm" && uid == 2000) 0 else -1
        fun resolveContentProvider(name: String, flags: Long, userId: Int): ProviderInfo? {
            lastFlags = flags
            return if (name == "auth") ProviderInfo().apply { packageName = "com.baba.callvault"; applicationInfo = android.content.pm.ApplicationInfo().apply { uid = 1_010_234; sourceDir = "/data/app/~~y==/com.baba.callvault-NEW==/base.apk" } } else null
        }
        fun getPackageInfo(pkg: String, flags: Long, userId: Int): PackageInfo? { lastFlags = flags; return null }
    }

    /** Before Android 13. */
    class FakeInt {
        var lastFlags: Any? = null
        fun resolveContentProvider(name: String, flags: Int, userId: Int): ProviderInfo? {
            lastFlags = flags
            return ProviderInfo().apply { packageName = "com.baba.callvault"; applicationInfo = android.content.pm.ApplicationInfo().apply { uid = 10234 } }
        }
        fun getPackageInfo(pkg: String, flags: Int, userId: Int): PackageInfo? { lastFlags = flags; return null }
    }

    @Test fun `long-flag platform`() {
        val fake = FakeLong(); val r = ReflectedPackageManager(fake)
        assertArrayEquals(arrayOf("p2000"), r.packagesForUid(2000))
        assertEquals(PackageReads.ProviderOwner("com.baba.callvault", 1_010_234), r.providerOwner("auth"))
        assertEquals(0L, fake.lastFlags)
        assertEquals("/data/app/~~y==/com.baba.callvault-NEW==/base.apk", r.providerSourceDir("auth"))
        assertNull(r.providerSourceDir("other"))
        assertNull(r.providerOwner("other"))
        r.signerHashes("com.baba.callvault")
        assertEquals(0x08000000L, fake.lastFlags)
    }

    @Test fun `a uid permission is granted, denied, or fails with a named reason`() {
        val r = ReflectedPackageManager(FakeLong())
        assertEquals(PermAnswer.GRANTED, r.uidPermission("granted.perm", 2000))
        assertEquals(PermAnswer.DENIED, r.uidPermission("other.perm", 2000))
        assertEquals(PermAnswer.NO_METHOD, ReflectedPackageManager(FakeInt()).uidPermission("granted.perm", 2000))
        class Throws { fun checkUidPermission(p: String, u: Int): Int = throw IllegalStateException("x") }
        assertEquals(PermAnswer.THREW, ReflectedPackageManager(Throws()).uidPermission("granted.perm", 2000))
    }

    @Test fun `int-flag platform`() {
        val fake = FakeInt(); val r = ReflectedPackageManager(fake)
        assertEquals(PackageReads.ProviderOwner("com.baba.callvault", 10234), r.providerOwner("auth"))
        assertEquals(0, fake.lastFlags)
        r.signerHashes("com.baba.callvault")
        assertEquals(0x08000000, fake.lastFlags)
    }

    @Test fun `a method the platform lacks, or a throwing one, is unreadable and never throws`() {
        assertNull(ReflectedPackageManager(Any()).packagesForUid(1))
        assertNull(ReflectedPackageManager(Any()).providerOwner("auth"))
        assertNull(ReflectedPackageManager(Any()).signerHashes("x"))
        assertNull(ReflectedPackageManager(Any()).providerSourceDir("auth"))
    }
}
