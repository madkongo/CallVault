/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.utils.AppLogger
import java.lang.reflect.Proxy

/**
 * [RecordOps.Source] on the phone (BabApps #579 D17): the AppOps service's own binder methods, by reflection, as the shell or root.
 * A poll is ONE filtered call, `getPackagesForOps([RECORD_AUDIO])`, read through `OpEntry.isRunning()`; the push is `startWatchingActive`.
 * Never a dump: the GH #97 class (an unfiltered AppOps dump held its global lock for seconds) is out of reach here.
 * Each call runs under [BoundedName.CAND_REC_OPS], [RecordOps.CAP_MS].
 *
 * Facts (read 2026-12-13, not run): AOSP IAppOpsService.aidl has `getPackagesForOps(in int[])` and `startWatchingActive(in int[], IAppOpsActiveCallback)`
 * from android-12.0.0_r1 to android-16.0.0_r1. `IAppOpsActiveCallback.opActiveChanged` is `(int op, int uid, String pkg, boolean active)` on
 * android-11.0.0_r1 and `(int op, int uid, String pkg, String tag, boolean active, int flags, int chainId)` from android-12.0.0_r1, so push is
 * used from Android 12 only. AppOpsService.startWatchingActive (android-12.0.0_r1:3519) silently narrows a caller without WATCH_APPOPS to its own
 * uid, so the permission is checked first.
 */
internal class AppOpsRecordSource(private val service: () -> Any? = { appOpsService() }) : RecordOps.Source {

    override fun poll(): Set<RecordOps.Holder>? =
        (BoundedCall.run(BoundedName.CAND_REC_OPS, RecordOps.CAP_MS, log = { AppLogger.d(TAG, it.render()) }) { pollNow() } as? BoundedResult.Done)?.value

    /** Unbounded; [poll] bounds it. A missing method or a malformed entry is unread (null), never a shorter list. */
    internal fun pollNow(): Set<RecordOps.Holder>? {
        val s = service() ?: return null
        val m = s.javaClass.methods.firstOrNull { it.name == "getPackagesForOps" && it.parameterTypes.contentEquals(arrayOf<Class<*>>(IntArray::class.java)) }
            ?: return null
        // A null response cannot establish coverage of the active recorder.
        val packages = m.invoke(s, intArrayOf(OP_RECORD_AUDIO)) as? List<*> ?: return null
        return packages.requireNoNulls().mapNotNullTo(HashSet<RecordOps.Holder>()) { p ->
            val ops = p.javaClass.getMethod("getOps").invoke(p) as List<*>
            val running = ops.requireNoNulls().any { e ->
                (e.javaClass.getMethod("getOp").invoke(e) as Int) == OP_RECORD_AUDIO && (e.javaClass.getMethod("isRunning").invoke(e) as Boolean)
            }
            if (!running) return@mapNotNullTo null
            val uid = p.javaClass.getMethod("getUid").invoke(p) as Int
            val pkg = p.javaClass.getMethod("getPackageName").invoke(p) as String
            if (uid < 0 || pkg.isBlank()) return null
            RecordOps.Holder(uid, pkg)
        }
    }

    override fun watch(onChange: (RecordOps.Holder, Boolean) -> Unit, onBroken: () -> Unit): Boolean {
        if (android.os.Build.VERSION.SDK_INT < PUSH_MIN_SDK) return false
        val granted = ReflectedPackageManager.system()?.uidPermission(WATCH_APPOPS, android.os.Process.myUid()) == PermAnswer.GRANTED
        if (!granted) return false
        val r = BoundedCall.run(BoundedName.CAND_REC_OPS, RecordOps.CAP_MS, log = { AppLogger.d(TAG, it.render()) }) { register(onChange, onBroken) }
        return (r as? BoundedResult.Done)?.value == true
    }

    private fun register(onChange: (RecordOps.Holder, Boolean) -> Unit, onBroken: () -> Unit): Boolean {
        val s = service() ?: return false
        // The callback interface is reached through the method's own parameter type, never loaded by name.
        val m = s.javaClass.methods.firstOrNull {
            it.name == "startWatchingActive" && it.parameterTypes.size == 2 && it.parameterTypes[1].name == CALLBACK_DESCRIPTOR
        } ?: return false
        val type = m.parameterTypes[1]
        val binder = callbackBinder(onChange, onBroken)
        // AppOpsService only asks the argument for asBinder(), so a Proxy of the interface will do (as AppStartBinderSender's uid observer).
        val proxy = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ -> if (method.name == "asBinder") binder else null }
        m.invoke(s, intArrayOf(OP_RECORD_AUDIO), proxy)
        held = binder
        return true
    }

    /** Kept so the registered callback is never collected while AppOpsService holds it. */
    @Volatile private var held: IBinder? = null

    companion object {
        private const val TAG = "CV:RecordOps"

        /** AppOpsManager.OP_RECORD_AUDIO (hidden constant, 27 since API 18). */
        const val OP_RECORD_AUDIO = 27

        private const val PUSH_MIN_SDK = 31
        private const val WATCH_APPOPS = "android.permission.WATCH_APPOPS"
        const val CALLBACK_DESCRIPTOR = "com.android.internal.app.IAppOpsActiveCallback"
        private const val MIN_TAIL_BYTES = 16

        /** The callback's one method, in the Android 12+ shape. A transaction that does not parse exactly is [onBroken]: the host then polls. */
        internal fun callbackBinder(onChange: (RecordOps.Holder, Boolean) -> Unit, onBroken: () -> Unit): Binder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
                val change = runCatching { parseActiveChanged(data) }.getOrNull()
                when {
                    change == null -> { AppLogger.w(TAG, "active-op callback in a shape this recorder cannot read: push off, polling from now"); onBroken() }
                    change.first == OP_RECORD_AUDIO -> onChange(change.second, change.third)
                }
                return true
            }
        }

        /** (op, holder, active) from `opActiveChanged(int, int, String, String, boolean, int, int)`; null when the parcel has another shape. */
        internal fun parseActiveChanged(data: Parcel): Triple<Int, RecordOps.Holder, Boolean>? {
            data.enforceInterface(CALLBACK_DESCRIPTOR)
            val op = data.readInt()
            val uid = data.readInt()
            val pkg = data.readString() ?: return null
            // The 12+ shape still holds the tag (>= its length word) and three ints; the 11 shape holds one int here.
            if (data.dataAvail() < MIN_TAIL_BYTES) return null
            data.readString() // attributionTag
            val active = data.readInt()
            data.readInt() // attributionFlags
            data.readInt() // attributionChainId
            if (data.dataAvail() != 0 || active !in 0..1) return null
            return Triple(op, RecordOps.Holder(uid, pkg), active == 1)
        }

        private fun appOpsService(): Any? {
            val binder = VoipCallCandidatesReads.serviceBinder(android.content.Context.APP_OPS_SERVICE) ?: return null
            // IAppOpsService is the type of AppOpsManager's own service field, and its Stub a nested class of it: nothing is loaded by name.
            val iface = android.app.AppOpsManager::class.java.getDeclaredField("mService").type
            val stub = iface.declaredClasses.firstOrNull { it.simpleName == "Stub" } ?: return null
            return stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        }
    }
}
