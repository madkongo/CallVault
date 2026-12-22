/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class AppCallNameLines(override val text: String) : LogTemplate {
    CO_NAME_TEMPLATE_USED("app call named by the custom file-name template (with its source tag)"),
    CO_NAME_TEMPLATE_LEGACY("app call named the fixed way (_voip): the custom file-name template cannot carry it ({})"),
    AN_MARKS_UNREADABLE("app-call name marks could not be read ({}); template-named app calls show as phone calls until the next start"),
    AN_MARK_CORRUPT("app-call name marks: {} unreadable entries skipped; those files show as phone calls"),
    AN_MARK_COMMIT_FAILED("app-call name mark could not be kept on disk ({}); it holds until the app restarts"),
    AN_MARK_REBUILT("app-call name mark rebuilt for a waiting app call before it is saved"),
    AN_TEMPLATE_UNREADABLE("app-call name marks: a file-name template could not be read ({}); names under it show the app and date only"),
    AN_MARK_REBUILD_NONE("app-call name mark: none rebuilt for a waiting app call (an older _voip name, or no template matches it)"),
    ;
    override val area get() = "APP_CALL_NAME"
}
