/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class WriterLines(override val text: String) : LogTemplate {
    VOCABULARY_HASH_MISMATCH("framework vocabulary not used: its hash does not match this build ({} bytes); skeletons print placeholders only"),
    VOCABULARY_INSTALL_REFUSED("framework vocabulary install refused: one is already installed"),
    VOCABULARY_UNREADABLE("framework vocabulary not used: its asset could not be read ({}); skeletons print placeholders only"),
    LOG_SALT_NOT_INSTALLED("log salt not installed: this install's salt could not be read; keys print k:? until the next start"),
    WRITER_RESTARTED("always-on writer restarted ({} since start, cause {})"),
    WRITER_RESTARTED_UNKNOWN("always-on writer restarted ({} since start, cause unknown)"),
    WRITER_DROPPED("(always-on writer: {} lines dropped, queue full)"),
    ;
    override val area get() = "WRITER"
}
