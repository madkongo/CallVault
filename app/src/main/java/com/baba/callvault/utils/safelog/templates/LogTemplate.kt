/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

/**
 * An always-on line's fixed text (BabApps #484, design W3-G12B2 §1.1). Only the area enums in this package implement it:
 * an enum's constructor is private, so no code can make a template at runtime, and TemplateGrammarTest holds every line
 * of every file here to a grammar in which a constructor argument can only be a string literal. `{}` is a placeholder.
 */
sealed interface LogTemplate {
    val text: String
    val area: String
    val name: String
    val wireId: String get() = "$area.$name"
}

/**
 * Every area enum, as a fixed list (TemplateRegistryTest holds it equal to the enums in this package), and every template
 * by its wire id (`AREA.NAME`), built on first use. A class literal does not initialise its enum, so the first log line
 * loads only its own area.
 */
object TemplateRegistry {
    val AREAS: List<Class<out LogTemplate>> = listOf(
        CallEndLines::class.java,
        WriterLines::class.java,
        DecisionLines::class.java,
        AdbLines::class.java,
        SwitchLines::class.java,
        SetupLines::class.java,
        RecorderLines::class.java,
        CallLines::class.java,
        VoipLines::class.java,
        VoipJudgeLines::class.java,
        KeepAliveLines::class.java,
        DriveLines::class.java,
        RescueLines::class.java,
        RepairLines::class.java,
        LibraryLines::class.java,
        CollectionLines::class.java,
        MiscLines::class.java,
        OrphanLines::class.java,
        MicHealLines::class.java,
        WdLines::class.java,
        SessionLines::class.java,
        SystemLines::class.java,
        UiLines::class.java,
        CallSwitchLines::class.java,
        ShizukuLines::class.java,
        TrustLines::class.java,
        CallWatchLines::class.java,
        TrashFileLines::class.java,
        TrashRouteLines::class.java,
        TextTrashLines::class.java,
        ConditionLines::class.java,
        UnMergeLines::class.java,
        AppCallNameLines::class.java,
        RemovalLines::class.java,
        EchoStartLines::class.java,
    )

    val all: List<LogTemplate> get() = AREAS.flatMap { it.enumConstants.orEmpty().toList() }

    val byWireId: Map<String, LogTemplate> by lazy { all.associateBy { it.wireId } }
}
