// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import org.dolphinemu.dolphinemu.features.settings.model.NativeConfig
import org.dolphinemu.dolphinemu.features.settings.model.Settings
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization

/**
 * The on-screen controls for Brawl. Project+'s launcher is a Wii program, so Dolphin would draw a
 * Wii Remote on the screen, but Brawl reads the GameCube controller in port 1: the buttons
 * showed and did nothing. This makes the overlay GameCube port 1's (a standard controller there).
 * The on or off switch is Dolphin's own (Settings, Controllers, Touch controls).
 */
object BrawlControls {
    private const val STANDARD_CONTROLLER = 6

    fun apply() {
        val layer = NativeConfig.LAYER_BASE
        // GameCube port 1 is a standard controller...
        NativeConfig.setInt(layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_CORE, "SIDevice0", STANDARD_CONTROLLER)
        // ...and the overlay (0..3 are the GameCube ports, 4..7 the Wii Remotes) drives it.
        NativeConfig.setInt(layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_ANDROID, "OverlayWiiController", 0)
        NativeConfig.setInt(layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_ANDROID, "OverlayGCController", 0)
        // Only that pad: with an emulated Wii Remote connected, Brawl's strap screen ("Press A to
        // continue") waits for the Wii Remote's A, which a GameCube overlay never presses.
        NativeConfig.setInt(layer, Settings.FILE_WIIMOTE, "Wiimote1", "Source", 0)
        // The SD card as the desktop launcher pins it (netplay_args.ts): this card, in, written to,
        // not rebuilt from a folder.
        val sd = java.io.File(DirectoryInitialization.getUserDirectory(), "Wii/sd.raw").path
        NativeConfig.setString(layer, Settings.FILE_DOLPHIN, "General", "WiiSDCardPath", sd)
        NativeConfig.setBoolean(layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_CORE, "WiiSDCard", true)
        NativeConfig.setBoolean(layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_CORE, "WiiSDCardAllowWrites", true)
        NativeConfig.setBoolean(layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_CORE, "WiiSDCardEnableFolderSync", false)
        NativeConfig.save(layer)
    }
}
