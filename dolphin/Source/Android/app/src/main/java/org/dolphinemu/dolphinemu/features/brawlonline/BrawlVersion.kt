// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import org.dolphinemu.dolphinemu.BuildConfig

/**
 * The two versions in this app: the Android app's own (tools/android/APP_VERSION, e.g. 1.2.5) and
 * the Brawl Online it plays (the desktop release it was built from, e.g. 0.2.42), shown together so
 * a screenshot or a report says what is installed.
 */
object BrawlVersion {
    val app: String get() = BuildConfig.BRAWL_APP_VERSION

    val brawlOnline: String get() = BrawlUpdater.installedVersion()

    /** "App 1.2.5 · Brawl Online 0.2.42" */
    fun label(): String = "App $app · Brawl Online $brawlOnline"
}
