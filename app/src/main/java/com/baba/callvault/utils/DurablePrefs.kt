/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

/**
 * Marks a class whose preferences must survive a process kill (fixer-checklist item 5). DurablePrefsCommitGuardTest
 * fails on `apply()` or `edit {}` without `commit = true` in a marked file, and requires each commit to be off the
 * main thread: [offMain] names the caller that guarantees it (a Worker), or the function uses withContext(Dispatchers.IO).
 */
@Retention(AnnotationRetention.SOURCE)
@Target(AnnotationTarget.CLASS)
annotation class DurablePrefs(val offMain: String = "")
