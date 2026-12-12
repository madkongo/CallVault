/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package android.telephony;

/** Compile-only stub of the framework's @SystemApi class (API 30+); only the getters the call watch reads. */
public final class PreciseCallState {
    public int getRingingCallState() { throw new RuntimeException("stub"); }
    public int getForegroundCallState() { throw new RuntimeException("stub"); }
    public int getBackgroundCallState() { throw new RuntimeException("stub"); }
}
