// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import org.dolphinemu.dolphinemu.features.settings.model.NativeConfig
import org.dolphinemu.dolphinemu.features.settings.model.Settings

/**
 * The on-screen controls for Brawl. Project+'s launcher is a Wii program, so Dolphin would draw a
 * Wii Remote on the screen, but Brawl reads the GameCube controller in port 1: the buttons
 * showed and did nothing. This makes the overlay GameCube port 1's (a standard controller there)
 * and turns it on or off for the next start of the game.
 */
object BrawlControls {
    private const val STANDARD_CONTROLLER = 6

    fun apply(touchControls: Boolean) {
        val layer = NativeConfig.LAYER_BASE
        // GameCube port 1 is a standard controller...
        NativeConfig.setInt(layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_CORE, "SIDevice0", STANDARD_CONTROLLER)
        // ...and the overlay (0..3 are the GameCube ports, 4..7 the Wii Remotes) drives it.
        NativeConfig.setInt(layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_ANDROID, "OverlayWiiController", 0)
        NativeConfig.setInt(layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_ANDROID, "OverlayGCController", 0)
        NativeConfig.setBoolean(
            layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_ANDROID, "ShowInputOverlay", touchControls,
        )
        NativeConfig.save(layer)
    }
}
