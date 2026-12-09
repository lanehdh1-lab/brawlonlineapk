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

    /**
     * Brawl Online installs no Wii system software, and Project+'s launcher needs none; Dolphin's
     * "Perform online system update" installs the System Menu, about fifty IOS titles, the boot
     * loaders and their tickets into the emulated Wii. With them there the Wii starts its
     * first-time setup (or fails to start the game). They are moved to `Wii/system-update-parked`,
     * which puts the Wii back as it was; only the System Menu's `data` (its settings file) stays.
     */
    fun parkSystemUpdate(userDir: java.io.File) {
        val wii = java.io.File(userDir, "Wii")
        val parked = java.io.File(wii, "system-update-parked")
        fun park(from: java.io.File, to: String) {
            if (!from.exists())
                return
            val target = java.io.File(parked, to).let {
                if (it.exists()) java.io.File(parked, "$to-${System.currentTimeMillis()}") else it
            }
            target.parentFile?.mkdirs()
            from.renameTo(target)
        }
        val titles = java.io.File(wii, "title/00000001")
        titles.listFiles()?.filter { it.isDirectory }?.forEach { title ->
            if (title.name == "00000002")
                park(java.io.File(title, "content"), "title/00000001/00000002/content")
            else
                park(title, "title/00000001/" + title.name)
        }
        park(java.io.File(wii, "ticket/00000001"), "ticket/00000001")
    }

    /**
     * Once, when the Wii has been through a system update or its first-time setup: everything of
     * the Wii's system side moves to `Wii/system-update-parked` (nothing is deleted) and Dolphin
     * makes it new at the next start: the System Menu's settings file (`setting.txt`), SYSCONF (what
     * the first-time setup writes: language, country...), the shared content and the system tickets.
     * Kept: the SD card, the Brawl save, `sys` (the title UIDs).
     */
    fun resetWiiSystemOnce(userDir: java.io.File) {
        val wii = java.io.File(userDir, "Wii")
        val marker = java.io.File(wii, ".system-reset-1")
        if (marker.exists())
            return
        val parked = java.io.File(wii, "system-update-parked")
        val touched = parked.exists()
        if (touched) {
            val stash = java.io.File(parked, "reset-" + System.currentTimeMillis())
            for (rel in listOf(
                "title/00000001", "ticket/00000001", "shared1", "shared2", "import", "tmp",
            )) {
                val from = java.io.File(wii, rel)
                if (!from.exists())
                    continue
                val to = java.io.File(stash, rel)
                to.parentFile?.mkdirs()
                from.renameTo(to)
            }
        }
        wii.mkdirs()
        runCatching { marker.writeText("1") }
    }

    fun apply() {
        parkSystemUpdate(java.io.File(DirectoryInitialization.getUserDirectory()))
        resetWiiSystemOnce(java.io.File(DirectoryInitialization.getUserDirectory()))
        val layer = NativeConfig.LAYER_BASE
        // GameCube port 1 is a standard controller...
        NativeConfig.setInt(layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_CORE, "SIDevice0", STANDARD_CONTROLLER)
        // ...and the overlay (0..3 are the GameCube ports, 4..7 the Wii Remotes) drives it.
        NativeConfig.setInt(layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_ANDROID, "OverlayWiiController", 0)
        NativeConfig.setInt(layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_ANDROID, "OverlayGCController", 0)
        // The emulated Wii Remote 1 stays: Brawl's first screen waits for its A (BrawlBootAssist).
        NativeConfig.setInt(layer, Settings.FILE_WIIMOTE, "Wiimote1", "Source", 1)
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
