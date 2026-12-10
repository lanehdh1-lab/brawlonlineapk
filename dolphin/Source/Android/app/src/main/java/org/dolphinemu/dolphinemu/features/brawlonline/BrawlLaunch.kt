// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import android.content.Context
import org.dolphinemu.dolphinemu.features.brawlonline.setup.BrawlDiagnostics
import org.dolphinemu.dolphinemu.features.brawlonline.setup.BrawlSave
import org.dolphinemu.dolphinemu.features.brawlonline.setup.BrawlSetupInstaller
import org.dolphinemu.dolphinemu.features.settings.model.BooleanSetting
import org.dolphinemu.dolphinemu.features.settings.model.NativeConfig
import org.dolphinemu.dolphinemu.features.settings.model.Settings
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
import java.io.File

/**
 * What the desktop launcher does on Play (launcher/src/dolphin/netplay_args.ts), before the
 * emulator starts: Project+ is only Project+ when P+'s netplay launcher DOL boots the Brawl disc
 * with the codes from P+'s SD card. Booting the Brawl disc itself gives plain Brawl, and the DOL
 * with no disc in the drive or without P+'s card gives a black screen. So this always boots the
 * launcher, with the disc set as Dolphin's Default ISO and the card pinned in.
 */
object BrawlLaunch {
    class NotReady(message: String) : Exception(message)

    /** Gets everything in place and returns the file to boot (the netplay launcher DOL). */
    fun prepare(context: Context, store: BrawlOnlineStore): String {
        val installer = BrawlSetupInstaller(context)
        var status = installer.status()
        if (!status.filesInstalled || status.launcherPath == null)
            throw NotReady("Project+'s files are not installed. Open Brawl Online > Game setup and do step 1.")

        // A Brawl disc chosen on the Brawl Online screen is the disc the launcher boots.
        val chosen = store.gamePath
        if (chosen != null && chosen != status.launcherPath && chosen != status.discPath) {
            if (installer.checkDisc(chosen).ok) {
                installer.useDisc(chosen)
                status = installer.status()
            }
        }
        val disc = status.discPath
            ?: throw NotReady("No Brawl ISO chosen. Open Brawl Online > Game setup and choose it (step 2).")
        if (!installer.checkDisc(disc).ok)
            throw NotReady("The Brawl ISO can no longer be read. Choose it again in Brawl Online > Game setup.")

        if (status.pluginAvailable && !status.pluginInstalled)
            installer.installPlugin()

        val user = File(DirectoryInitialization.getUserDirectory())
        val layer = NativeConfig.LAYER_BASE
        // The SD card as the desktop launcher pins it: P+'s card, in, written to, not rebuilt from a folder.
        NativeConfig.setString(layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_GENERAL, "WiiSDCardPath", installer.sdCard.path)
        NativeConfig.setBoolean(layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_CORE, "WiiSDCard", true)
        NativeConfig.setBoolean(layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_CORE, "WiiSDCardAllowWrites", true)
        NativeConfig.setBoolean(layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_CORE, "WiiSDCardEnableFolderSync", false)
        // The disc the launcher boots, set again in case another setting layer lost it.
        NativeConfig.setString(layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_CORE, "DefaultISO", disc)
        // The online input delay chosen on the Brawl Online screen.
        BrawlInputDelay.writeConfig(store.inputDelay)
        NativeConfig.save(layer)
        // Without the Brawl save Project+ stops at "Create save file" and waits for a button.
        runCatching { BrawlSave.ensure(user) }
        // A connected controller plays GameCube port 1 with the on-screen controls hidden
        // (BrawlGamepad); without one, the overlay as last set.
        runCatching { BrawlGamepad.setUp(context, store.touchControls, BooleanSetting.MAIN_SHOW_INPUT_OVERLAY.boolean) }
            .onFailure {
                org.dolphinemu.dolphinemu.utils.Log.warning("[BrawlGamepad] set-up failed: $it")
                runCatching { BrawlControls.apply(BooleanSetting.MAIN_SHOW_INPUT_OVERLAY.boolean) }
            }
        // The desktop's per-game settings for P+'s launchers (dolphin/Data/user/GameSettings, which
        // the desktop launcher ships in Dolphin's User folder): dual core with the deterministic GPU
        // thread (GPUDeterminismMode fake-completion). Rollback needs it: without it a rollback can
        // desync the GPU FIFO and hang the match.
        runCatching { installGameSettings(context, user) }
        runCatching { BrawlDiagnostics.enableLogging() }
        runCatching { BrawlDiagnostics.noteLaunch(status.launcherPath!!, disc) }
        return status.launcherPath!!
    }

    private const val GAME_SETTINGS_ASSETS = "brawl-gamesettings"

    /** Copies the bundled launcher game settings into User/GameSettings when they differ. */
    fun installGameSettings(context: Context, user: File) {
        val names = context.assets.list(GAME_SETTINGS_ASSETS) ?: return
        val dir = File(user, "GameSettings").apply { mkdirs() }
        for (name in names) {
            val bytes = context.assets.open("$GAME_SETTINGS_ASSETS/$name").use { it.readBytes() }
            val target = File(dir, name)
            if (!target.exists() || !target.readBytes().contentEquals(bytes))
                target.writeBytes(bytes)
        }
    }
}
