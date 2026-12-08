// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline.setup

import java.io.File

/**
 * Gives the emulator's NAND a Brawl save before the game starts, so Project+ does not stop at
 * "Create save file for Project+?" (launcher/src/dolphin/install/brawl_save.ts). The save's data
 * files come from P+'s own save template (`<User>/NetplaySave`). A save with a banner.bin of the
 * game's size stays as it is; files without one are what is left of a broken save and are removed;
 * a banner of another size is a save P+ refuses and is moved to `<User>/SaveBackups/RSBE`.
 */
object BrawlSave {
    private const val BANNER = "banner.bin"
    private const val BANNER_SIZE = 0x72a0L
    private val SAVE_DIR = listOf("title", "00010000", "52534245", "data")

    private fun saveDir(root: File) = SAVE_DIR.fold(root) { dir, part -> File(dir, part) }

    private fun usable(dir: File): Boolean =
        dir.listFiles()?.any { it.isFile && it.name.equals(BANNER, true) && it.length() == BANNER_SIZE } == true

    /** Returns true when the NAND has a save the game boots with afterwards. */
    fun ensure(userDir: File): Boolean {
        val dir = saveDir(File(userDir, "Wii"))
        if (usable(dir))
            return true
        val template = saveDir(File(userDir, "NetplaySave"))
        val files = template.listFiles()?.filter { it.isFile } ?: return false
        val templateBanner = files.firstOrNull { it.name.equals(BANNER, true) }
        if (files.isEmpty() || (templateBanner != null && templateBanner.length() != BANNER_SIZE))
            return false

        val existing = dir.listFiles()?.filter { it.isFile }.orEmpty()
        if (existing.any { it.name.equals(BANNER, true) }) {
            val stamp = System.currentTimeMillis().toString()
            val backup = File(File(userDir, "SaveBackups/RSBE"), stamp)
            backup.parentFile?.mkdirs()
            if (!dir.renameTo(backup)) {
                dir.copyRecursively(backup, true)
                dir.deleteRecursively()
            }
        } else {
            existing.forEach { it.delete() }
        }

        val staging = File(dir.parentFile, "data.seeding")
        staging.deleteRecursively()
        staging.mkdirs()
        files.forEach { it.copyTo(File(staging, it.name), true) }
        dir.deleteRecursively()
        return staging.renameTo(dir)
    }
}
