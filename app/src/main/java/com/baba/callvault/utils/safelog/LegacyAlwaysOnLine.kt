/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

/**
 * Marks a way to write an always-on line from a raw String (BabApps #484, design W3-G12B2 §7.1): every String overload of
 * an always-on sink, and every function that forwards a String parameter to one. Using it needs an opt-in, at level
 * ERROR, so a file that has not opted in cannot call it: a new always-on line is written as a [SafeLine] or it does not
 * compile. A file that still uses the old form carries `@file:OptIn(LegacyAlwaysOnLine::class)`, put there by
 * `tools/g12b2/optin-headers.sh`; the batch that moves a file's lines deletes its header, and from then on the compiler
 * refuses every String call left in it. F-end deletes the marker and the String forms.
 *
 * BINARY retention (lint's ExperimentalAnnotationRetention): WriteEntryPointsTest and LegacyAlwaysOnOptInTest read the marker from source.
 */
@RequiresOptIn("Always-on lines are typed only (BabApps #484); this String form goes at F-end.", level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
annotation class LegacyAlwaysOnLine
