// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline.setup

import android.content.Context
import android.os.StatFs
import org.dolphinemu.dolphinemu.features.settings.model.NativeConfig
import org.dolphinemu.dolphinemu.features.settings.model.StringSetting
import org.dolphinemu.dolphinemu.model.GameFile
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Project+'s release, as the launcher pins it (launcher/src/dolphin/install/pplus_release.ts). */
object PplusRelease {
    const val VERSION = "v3.2.1"
    const val URL =
        "https://github.com/Project-Plus-Development-Team/Project-Plus-Dolphin/releases/download/v3.2.1/Project%2B.v3.2.1.Netplay.Windows.zip"

    const val SD_CARD_ENTRY = "user/Wii/sd.raw"
    const val SD_CARD_SIZE = 2_097_152_000L
    val LAUNCHER_ENTRIES = listOf(
        "user/Launcher/Project+ Netplay Launcher.dol",
        "user/Launcher/Project+ Offline Launcher.dol",
    )
    const val LAUNCHER_SIZE = 354_624L
    const val NETPLAY_SAVE_PREFIX = "Sys/NetplaySave/"
    const val NETPLAY_SAVE_SIZE = 16_694_812L

    const val UNPACKED_SIZE = 2_114_556_060L
}

/** What is done so far, from what is on disk. */
data class SetupStatus(
    val filesInstalled: Boolean = false,
    val pluginInstalled: Boolean = false,
    val pluginAvailable: Boolean = true,
    val discPath: String? = null,
    val discOk: Boolean = false,
    val launcherPath: String? = null,
)

/** Which part of the files step is running, and its progress in bytes. */
data class SetupProgress(val label: String, val done: Long, val total: Long)

/** The Brawl disc as checked: what it is and whether Project+ can use it. */
data class DiscCheck(val ok: Boolean, val message: String, val path: String? = null)

/**
 * The game setup the launcher does on a PC: Project+'s card, save template and launcher files
 * from P+'s release (A), our game plugin on that card (B) and the Brawl disc (C). Everything goes
 * under Dolphin's user folder, where the emulator reads it.
 */
class BrawlSetupInstaller(context: Context) {
    private val appContext = context.applicationContext

    private val userDir: File get() = File(DirectoryInitialization.getUserDirectory())
    val sdCard: File get() = File(userDir, "Wii/sd.raw")
    private val netplaySave: File get() = File(userDir, "NetplaySave")
    private val launcherDir: File get() = File(userDir, "Launcher")
    val netplayLauncher: File get() = File(launcherDir, "Project+ Netplay Launcher.dol")
    private val marker: File get() = File(File(userDir, "Online").also { it.mkdirs() }, "setup.json")

    private fun readMarker(): JSONObject = try {
        JSONObject(marker.readText())
    } catch (_: Exception) {
        JSONObject()
    }

    private fun writeMarker(update: JSONObject.() -> Unit) {
        val o = readMarker()
        o.update()
        val tmp = File(marker.parentFile, "setup.json.tmp")
        tmp.writeText(o.toString(2))
        if (!tmp.renameTo(marker))
            throw IOException("Could not save the setup state.")
    }

    // ---- Status -------------------------------------------------------------------------------

    fun status(): SetupStatus {
        val m = readMarker()
        val cardIsPplus = sdCard.isFile && BrawlSetupNative.checkProjectPlusCard(sdCard.path) == BrawlSetupNative.OK
        val files = cardIsPplus && m.optString("pplus") == PplusRelease.VERSION &&
            netplayLauncher.isFile && netplaySave.isDirectory
        val plugin = bundledPlugin()
        val disc = StringSetting.MAIN_DEFAULT_ISO.string.takeIf { it.isNotEmpty() }
        return SetupStatus(
            filesInstalled = files,
            pluginInstalled = files && plugin != null && m.optString("plugin") == plugin.sha256,
            pluginAvailable = plugin != null,
            discPath = disc,
            discOk = disc != null && m.optString("disc") == disc,
            launcherPath = netplayLauncher.takeIf { it.isFile }?.path,
        )
    }

    // ---- A: Project+'s files ------------------------------------------------------------------

    /**
     * Takes the SD card, the launcher files and the save template out of P+'s release zip.
     * An existing Project+ card is kept (the game saves to it); any other card is set aside.
     */
    fun installFiles(cancelled: () -> Boolean, progress: (SetupProgress) -> Unit) {
        val needed = PplusRelease.UNPACKED_SIZE + 200L * 1024 * 1024
        userDir.mkdirs()
        val free = StatFs(userDir.path).availableBytes
        if (free < needed)
            throw IOException(
                "Not enough free space: Project+'s files need about ${needed / (1024 * 1024)} MB, " +
                    "${free / (1024 * 1024)} MB are free."
            )

        progress(SetupProgress("Reading Project+'s download", 0, 1))
        val zip = RemoteZip(PplusRelease.URL)
        val entries = zip.entries()

        val card = entries[PplusRelease.SD_CARD_ENTRY]
            ?: throw IOException("Project+'s download has no SD card (${PplusRelease.SD_CARD_ENTRY}).")
        if (card.size != PplusRelease.SD_CARD_SIZE)
            throw IOException("Project+'s SD card is not the expected version. Update the app.")
        val launchers = PplusRelease.LAUNCHER_ENTRIES.map {
            entries[it] ?: throw IOException("Project+'s download has no $it.")
        }
        if (launchers.any { it.size != PplusRelease.LAUNCHER_SIZE })
            throw IOException("Project+'s launcher files are not the expected version. Update the app.")
        val saveEntries = entries.values.filter {
            it.name.startsWith(PplusRelease.NETPLAY_SAVE_PREFIX) && !it.name.endsWith("/")
        }
        if (saveEntries.sumOf { it.size } != PplusRelease.NETPLAY_SAVE_SIZE)
            throw IOException("Project+'s save template is not the expected version. Update the app.")

        val keepCard = sdCard.isFile && BrawlSetupNative.checkProjectPlusCard(sdCard.path) == BrawlSetupNative.OK
        val total = (if (keepCard) 0L else card.size) + launchers.sumOf { it.size } + saveEntries.sumOf { it.size }
        var done = 0L
        val report = { label: String -> { n: Long -> done += n; progress(SetupProgress(label, done, total)) } }

        if (!keepCard) {
            if (sdCard.isFile) {
                // Dolphin's own blank card, or another one: keep it next to the new one.
                val old = File(sdCard.parentFile, "sd.raw.old")
                old.delete()
                if (!sdCard.renameTo(old))
                    throw IOException("Could not move the old SD card aside.")
            }
            zip.extract(card, sdCard, cancelled, report("Project+ SD card"))
            writeMarker { remove("plugin") }
        }
        for (entry in launchers) {
            zip.extract(entry, File(launcherDir, entry.name.substringAfterLast('/')), cancelled, report("Launcher files"))
        }
        // The save template is replaced whole: a half-copied one would give a broken Wii save.
        val newSave = File(userDir, "NetplaySave.new")
        newSave.deleteRecursively()
        for (entry in saveEntries) {
            val relative = entry.name.removePrefix(PplusRelease.NETPLAY_SAVE_PREFIX)
            val target = File(newSave, relative)
            if (!target.canonicalPath.startsWith(newSave.canonicalPath + File.separator))
                throw IOException("Project+'s download has an unsafe file name.")
            zip.extract(entry, target, cancelled, report("Brawl save template"))
        }
        netplaySave.deleteRecursively()
        if (!newSave.renameTo(netplaySave))
            throw IOException("Could not install the save template.")
        writeMarker { put("pplus", PplusRelease.VERSION) }
        runCatching { BrawlSave.ensure(userDir) }
    }

    // ---- B: the game plugin -------------------------------------------------------------------

    class Plugin(val sha256: String, val size: Long)

    /** The plugin shipped in this APK (assets/brawlonline/), or null in a build without it. */
    fun bundledPlugin(): Plugin? = try {
        val manifest = JSONObject(appContext.assets.open(ASSET_MANIFEST).bufferedReader().use { it.readText() })
        Plugin(manifest.getString("sha256"), manifest.getLong("size"))
    } catch (_: Exception) {
        null
    }

    /** Puts the plugin on the card at `/Project+/pf/plugins/PPOnline.rel`. */
    fun installPlugin() {
        val plugin = bundledPlugin()
            ?: throw IOException("This build of the app has no game plugin. Install a newer build.")
        if (!status().filesInstalled)
            throw IOException("Install Project+'s files first.")
        val temp = File(appContext.cacheDir, "PPOnline.rel")
        appContext.assets.open(ASSET_PLUGIN).use { input -> temp.outputStream().use { input.copyTo(it) } }
        try {
            val digest = MessageDigest.getInstance("SHA-256").digest(temp.readBytes())
                .joinToString("") { "%02x".format(it) }
            if (digest != plugin.sha256 || temp.length() != plugin.size)
                throw IOException("The game plugin inside the app is damaged. Install the app again.")
            val result = BrawlSetupNative.installPlugin(sdCard.path, temp.path, PLUGIN_SD_PATH)
            if (result != BrawlSetupNative.OK)
                throw IOException("Could not put the game plugin on the SD card: ${BrawlSetupNative.describe(result)}.")
        } finally {
            temp.delete()
        }
        writeMarker { put("plugin", plugin.sha256) }
    }

    // ---- C: the Brawl disc --------------------------------------------------------------------

    /** Reads the disc at [path] (a file path or a content URI) and says whether Project+ can use it. */
    fun checkDisc(path: String): DiscCheck {
        val file = GameFile.parse(path)
            ?: return DiscCheck(false, "Dolphin cannot read this file as a GameCube or Wii disc image.")
        val id = file.getGameId()
        return when {
            id == BRAWL_NTSC_U -> {
                // Unmodified, as the desktop launcher requires (brawl_disc.ts): P+ reads the
                // costumes its card does not have from the disc, and a modded image's bigger ones
                // freeze the game where it loads the fighters (2026-12-09 reports).
                val text = runCatching { BrawlSetupNative.discCheck(path) }.getOrNull()
                val retail = text?.let { retailFromCheck(it) }
                val damagedAt = text?.let { damagedFrom(it) }
                // Warned, not refused, until the check is confirmed on phones (a false "modified"
                // would lock a player out); the diagnostic report shows the details.
                if (damagedAt != null)
                    DiscCheck(
                        true,
                        "Warning: this copy of Brawl is damaged from about %.1f GB on (its data fails the disc's own checks there). ".format(damagedAt / 1e9) +
                            "The game freezes when it loads fighters or stages from that part. Copy the ISO to the phone again " +
                            "(the whole file, about 8 GB; an SD card or USB stick formatted FAT32 cuts files at 4 GB) and choose it here.",
                        path,
                    )
                else if (retail == false)
                    DiscCheck(
                        true,
                        "Warning: this Brawl image looks modified. Project+ online needs an unmodified " +
                            "NTSC-U Brawl (Rev 1 or Rev 2), as the desktop launcher does; a modified one can " +
                            "freeze the game when it loads fighters.",
                        path,
                    )
                else DiscCheck(true, "NTSC-U Brawl (${file.getTitle()}).", path)
            }
            id.startsWith("RSB") -> DiscCheck(
                false,
                "This is Brawl ($id), but Project+ needs the NTSC-U version ($BRAWL_NTSC_U).",
            )
            else -> DiscCheck(false, "This is not Super Smash Bros. Brawl (it is ${file.getTitle()}, $id).")
        }
    }

    /**
     * True for an unmodified NTSC-U Brawl (Rev 1 or 2), false for a changed one, null when it
     * cannot tell (the check failed to read the image).
     */
    fun retailBrawl(path: String): Boolean? =
        runCatching { BrawlSetupNative.discCheck(path) }.getOrNull()?.let { retailFromCheck(it) }

    /** [retailBrawl] from discCheck's text. */
    fun retailFromCheck(text: String): Boolean? {
        val gameData = Regex("(?m)^game_data: ([0-9a-f]{40})$").find(text)?.groupValues?.get(1) ?: return null
        return gameData in RETAIL_GAME_DATA
    }

    /** Makes [path] the disc Project+'s launcher boots (Dolphin's Default ISO). */
    fun useDisc(path: String) {
        StringSetting.MAIN_DEFAULT_ISO.setString(NativeConfig.LAYER_BASE, path)
        NativeConfig.save(NativeConfig.LAYER_BASE)
        writeMarker { put("disc", path) }
    }

    companion object {
        /**
         * The place in the image file (bytes) where its data first fails the disc's own hashes,
         * from discCheck's text, or null when every checked block is good.
         */
        fun damagedFrom(text: String): Long? {
            val bad = Regex("(?m)^map .* bad (\\d+)$").findAll(text).sumOf { it.groupValues[1].toInt() }
            if (bad == 0) return null
            return Regex("(?m)^first_bad_raw: 0x([0-9a-f]+)$").find(text)?.groupValues?.get(1)?.toLong(16)
        }

        const val BRAWL_NTSC_U = "RSBE01"
        /** launcher/src/dolphin/brawl_disc.ts BRAWL_NTSC_U_GAME_DATA: Rev 1, Rev 2. */
        val RETAIL_GAME_DATA = setOf(
            "0d79fc54ef81e223b65eb8d4b1854643fc677554",
            "e6ae2404f96cff10be1c4dda8559001c3a7dfd34",
        )
        const val ASSET_PLUGIN = "brawlonline/PPOnline.rel"
        const val ASSET_MANIFEST = "brawlonline/PPOnline.json"
        const val PLUGIN_SD_PATH = "/Project+/pf/plugins/PPOnline.rel"
    }
}
