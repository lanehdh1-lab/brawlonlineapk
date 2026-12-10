// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import org.dolphinemu.dolphinemu.features.settings.model.NativeConfig
import org.dolphinemu.dolphinemu.features.settings.model.Settings

/**
 * The online input delay, as the desktop launcher's Settings > Game > Input Delay sets it
 * (launcher/src/common/input_delay.ts): Dolphin.ini `[Online] InputDelay` before the game starts,
 * and `Online/input-delay.json` while it runs (core Rooms.cpp PollInputDelayRequest, which applies
 * it from the game's next frame). More delay: fewer rollbacks (less stutter and teleporting) on a
 * slow or unsteady connection; less delay: snappier controls.
 *
 * The setting: a profile (0 Normal, the default; -1 Aggressive; -2 Smooth) has Dolphin pick the
 * frames from the ping at the start of each game; 1-8 frames as they are, 0 frames as -3; Match
 * Offline (-4, the launcher's own) is played as 2 frames.
 */
object BrawlInputDelay {
    const val NORMAL = 0
    const val MATCH_OFFLINE = -4
    private const val ZERO_FRAMES = -3
    private const val MATCH_OFFLINE_FRAMES = 2

    data class Option(val setting: Int, val label: String, val detail: String)

    val OPTIONS: List<Option> = listOf(
        Option(NORMAL, "Automatic: Normal", "Picked from the ping each game (recommended)"),
        Option(-1, "Automatic: Aggressive", "Less delay, more rollbacks"),
        Option(-2, "Automatic: Smooth", "More delay, fewer rollbacks (cellular, weak Wi-Fi)"),
        Option(MATCH_OFFLINE, "Match Offline", "2 frames, feels like playing offline"),
        Option(ZERO_FRAMES, "Fixed: 0 frames", "Lowest delay"),
    ) + (1..8).map { Option(it, "Fixed: $it frame" + if (it == 1) "" else "s", "") }

    fun label(setting: Int): String = OPTIONS.firstOrNull { it.setting == setting }?.label ?: OPTIONS[0].label

    /** The setting as the game takes it: Match Offline as its frames, anything unknown as Normal. */
    fun forGame(setting: Int): Int = when {
        setting == MATCH_OFFLINE -> MATCH_OFFLINE_FRAMES
        OPTIONS.any { it.setting == setting } -> setting
        else -> NORMAL
    }

    /** Dolphin.ini, for the next start of the game (BrawlLaunch.prepare saves the layer). */
    fun writeConfig(setting: Int) {
        NativeConfig.setInt(NativeConfig.LAYER_BASE, Settings.FILE_DOLPHIN, "Online", "InputDelay", forGame(setting))
    }
}
