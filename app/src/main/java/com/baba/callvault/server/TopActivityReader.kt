/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The package of the activity in front, asked of the system from the recorder process (shell uid), which can use the
 * hidden task APIs and does not die with adbd the way the app's own ADB shell does (audit #10). Same reflection style as
 * [SystemAudioReader]. Every route returns null when the platform does not answer; nothing here throws.
 */
internal object TopActivityReader {
    /** The `diagnosticDump` key; an older recorder does not know it and answers null. */
    const val DUMP_KEY = "top_activity"

    /** `com.android.settings/.SubSettings` or `ComponentName{pkg/cls}` to `com.android.settings`; null for anything else. */
    fun packageFromComponent(text: String?): String? =
        text?.let { COMPONENT_RE.find(it)?.groupValues?.get(1) }

    private val COMPONENT_RE = Regex("""([A-Za-z][\w]*(?:\.[\w]+)+)/""")

    /**
     * Tries the task APIs newest first: `getFocusedRootTaskInfo()` (Android 12+), then `getTasks` in its several shapes.
     * Resolved on the public `IActivityTaskManager` interface, as [SystemAudioReader] does for audio.
     */
    fun topPackage(): String? = runCatching {
        val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null) ?: return null
        val iface = Class.forName("android.app.IActivityTaskManager")
        focused(iface, atm) ?: tasks(iface, atm)
    }.getOrNull()

    private fun focused(iface: Class<*>, atm: Any): String? = runCatching {
        val info = iface.getMethod("getFocusedRootTaskInfo").invoke(atm) ?: return null
        componentText(info)
    }.getOrNull()

    private fun tasks(iface: Class<*>, atm: Any): String? {
        val list = runCatching { iface.getMethod("getTasks", Int::class.javaPrimitiveType).invoke(atm, 1) }.getOrNull()
            ?: runCatching {
                iface.getMethod("getTasks", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                    .invoke(atm, 1, false, false, -1)
            }.getOrNull()
        val first = (list as? List<*>)?.firstOrNull() ?: return null
        return componentText(first)
    }

    /** `topActivity` as a field or getter on a task or root-task info, read as text and as its package name. */
    private fun componentText(info: Any): String? {
        val top = runCatching { info.javaClass.getField("topActivity").get(info) }.getOrNull()
            ?: runCatching { info.javaClass.getMethod("getTopActivity").invoke(info) }.getOrNull()
        val pkg = top?.let { c -> runCatching { c.javaClass.getMethod("getPackageName").invoke(c) as? String }.getOrNull() }
        return pkg?.takeIf { it.isNotBlank() }
    }
}

/** Test-visible handle: [TopActivityReader] is internal to the module's main code. */
object TopActivityReaderTestAccess {
    fun packageFromComponent(text: String?): String? = TopActivityReader.packageFromComponent(text)
}

/** The dump key, public so the app side can ask without seeing the internal reader. */
object TopActivityReaderKey { const val VALUE = TopActivityReader.DUMP_KEY }
