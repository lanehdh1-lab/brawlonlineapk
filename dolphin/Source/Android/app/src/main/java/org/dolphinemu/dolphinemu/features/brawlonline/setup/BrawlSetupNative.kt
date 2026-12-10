// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline.setup

/** jni/BrawlSetup.cpp: the game plugin on Project+'s SD card image, through Dolphin's FatFs. */
object BrawlSetupNative {
    const val OK = 0
    const val CANNOT_OPEN_IMAGE = 1
    const val CANNOT_OPEN_PLUGIN = 2
    const val WRITE_FAILED = 3
    const val NOT_PROJECT_PLUS = 4
    const val FATFS_BASE = 100

    /** Writes [pluginPath] to [sdPath] (a path on the card, e.g. `/Project+/pf/plugins/PPOnline.rel`). */
    @JvmStatic
    external fun installPlugin(imagePath: String, pluginPath: String, sdPath: String): Int

    /** [OK] when the image is a FAT card with a `/Project+` folder. */
    @JvmStatic
    external fun checkProjectPlusCard(imagePath: String): Int

    /** Where the game's CPU is (PC, LR, call stack, scene); "" when no game runs. */
    @JvmStatic
    external fun cpuSnapshot(): String

    /** Whether a disc image is unmodified Brawl: "key: value" lines (game_data, h3_ok, file sizes). */
    @JvmStatic
    external fun discCheck(path: String): String

    /** Bytes of the image file at [offset] through Dolphin's disc reader; empty when the read fails. */
    @JvmStatic
    external fun rawRead(path: String, offset: Long, length: Int): ByteArray

    /** Counts the paused game as running for the server (one beat). */
    @JvmStatic
    external fun keepAlive()

    /** The online session backend connected matches are handed to; "" when none (matches stall). */
    @JvmStatic
    external fun sessionBackend(): String

    /** The online chat as JSON (BrawlChatOverlay); "" when [knownSerial] is still current. */
    @JvmStatic
    external fun chatView(knownSerial: Long): String

    /** Sends a chat message: "sent", "empty", "no-group", "no-readers" or "too-fast". */
    @JvmStatic
    external fun chatSend(text: String): String

    /** The launcher's quick-chat messages, one per line ("" when none). */
    @JvmStatic
    external fun quickChat(): String

    fun describe(code: Int): String = when {
        code == OK -> "ok"
        code == CANNOT_OPEN_IMAGE -> "the SD card image could not be opened"
        code == CANNOT_OPEN_PLUGIN -> "the game plugin could not be read"
        code == WRITE_FAILED -> "writing to the SD card failed"
        code == NOT_PROJECT_PLUS -> "the SD card is not Project+'s"
        code >= FATFS_BASE -> "the SD card's file system reported error ${code - FATFS_BASE}"
        else -> "error $code"
    }
}
