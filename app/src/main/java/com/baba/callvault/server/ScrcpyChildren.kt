/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.concurrent.TimeUnit

/**
 * The scrcpy-server children this recorder started. A child that outlives its session holds the microphone as the shell
 * uid; [RecorderSession.stop] only asks it to end (and clears our own leftover servers by their CLASSPATH), so a stuck one is remembered here to be killed
 * by force when a stuck microphone is being cleared (GitHub #92).
 */
internal object ScrcpyChildren {
    private val children = java.util.Collections.synchronizedSet(LinkedHashSet<Process>())

    fun add(process: Process) { children.add(process) }

    fun remove(process: Process) { children.remove(process) }

    /** Forgets [process] only once it has ended: one that outlived its grace wait stays known so it can be killed. */
    fun removeIfDead(process: Process) { if (!process.isAlive) children.remove(process) }

    fun knownForTest(): Int = children.size

    /** Kills every remembered child that is still alive, by force; returns how many were. */
    fun killAll(): Int {
        val alive = synchronized(children) { children.filter { it.isAlive } }
        alive.forEach { runCatching { it.destroyForcibly().waitFor(2, TimeUnit.SECONDS) } }
        synchronized(children) { children.removeAll { !it.isAlive } }
        return alive.size
    }
}
