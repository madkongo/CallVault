/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File

/** G02-D3 (#393, F4): the IMS package set is found through the PackageManager, and the manifest lets Android 11+ show it to us. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class CarrierUidSourcesTest {

    private fun imsService(uid: Int, pkg: String) = ResolveInfo().apply {
        serviceInfo = ServiceInfo().apply { packageName = pkg; name = "ImsSvc"; applicationInfo = ApplicationInfo().apply { this.uid = uid; packageName = pkg; flags = ApplicationInfo.FLAG_SYSTEM } }
    }

    @Test fun `an ImsService package under an app uid is found through the PackageManager`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        shadowOf(app.packageManager).addResolveInfoForIntent(Intent(CarrierUidSources.IMS_SERVICE_ACTION), imsService(10234, "vendor.ims"))
        val set = CarrierUidSources.read(app)
        assertTrue(set.imsFound)
        assertTrue(10234 in set.uids)
        assertTrue("the phone and system uids are always in", android.os.Process.PHONE_UID in set.uids && android.os.Process.SYSTEM_UID in set.uids)
    }

    @Test fun `a PackageManager that throws gives no ims set, never an empty guess`() {
        val pm = mockk<PackageManager>()
        every { pm.queryIntentServices(any<Intent>(), any<Int>()) } throws SecurityException("hidden")
        assertNull(CarrierUidSources.imsPackageUids(pm))
    }

    @Test fun `with no IMS package declared the set is system and phone and imsFound is false`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        assertFalse(CarrierUidSources.read(app).imsFound)
    }

    private fun manifest(): String = listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml")).first { it.exists() }.readText()

    @Test fun `the manifest queries the ImsService action so Android 11 plus shows the IMS package`() {
        val m = manifest()
        val queries = Regex("<queries>(.*?)</queries>", RegexOption.DOT_MATCHES_ALL).findAll(m).map { it.groupValues[1] }.toList()
        assertTrue(queries.any { Regex("""<intent>\s*<action android:name="${CarrierUidSources.IMS_SERVICE_ACTION}"\s*/>\s*</intent>""").containsMatchIn(it) })
        assertEquals("one action string everywhere", "android.telephony.ims.ImsService", CarrierUidSources.IMS_SERVICE_ACTION)
    }
}
