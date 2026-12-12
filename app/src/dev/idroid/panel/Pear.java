// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * What Pear, a build based on iDroid, does differently, in one place. Pear installs beside
 * iDroid under its own application id (scripts/build-apk.sh) and carries none of iDroid's
 * name or picture (TRADEMARKS.md).
 */
final class Pear {
    /**
     * While iOS starts, the panel shows what iOS draws (its own boot screen, the Apple logo
     * as the firmware has it) from iOS's first frame, black before that, instead of iDroid's
     * boot animation over it.
     */
    static final boolean IOS_BOOT_SCREEN = true;

    private Pear() {}
}
