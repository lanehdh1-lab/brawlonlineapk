// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import android.content.Context
import android.hardware.usb.UsbManager
import android.os.Build
import android.view.InputDevice
import org.dolphinemu.dolphinemu.features.input.model.ControllerInterface
import org.dolphinemu.dolphinemu.features.input.model.MappingCommon
import org.dolphinemu.dolphinemu.features.input.model.controlleremu.EmulatedController
import org.dolphinemu.dolphinemu.features.settings.model.NativeConfig
import org.dolphinemu.dolphinemu.features.settings.model.Settings
import org.dolphinemu.dolphinemu.utils.Log
import java.io.File

/**
 * A controller for Brawl, set up when the game starts (BrawlLaunch.prepare):
 * - a GameCube controller adapter (Nintendo's, or one in its mode) plays GameCube port 1 directly;
 * - a Bluetooth or USB gamepad (Xbox, PlayStation, Switch Pro, most Android pads) gets GameCube
 *   port 1 mapped to it, laid out as a GameCube controller: A south, B west, X east, Y north, Z on
 *   the right bumper, L/R on the triggers (analog, a full press shields) and the left bumper as a
 *   second L, the right stick as the C-Stick.
 * The on-screen controls are hidden while a controller plays and come back when it is gone. A
 * mapping changed by hand in Dolphin's controller settings for the same controller is kept: the
 * layout is only written when port 1 is not already that controller's.
 */
object BrawlGamepad {
    enum class Kind { GAMEPAD, GC_ADAPTER }
    data class Pad(val kind: Kind, val name: String)

    private const val GC_CONTROLLER = 6
    private const val WIIU_ADAPTER = 12
    private const val NINTENDO_VID = 0x057E
    private const val GC_ADAPTER_PID = 0x0337
    private const val PROFILE_NAME = "Brawl Online Controller"
    private const val PREFS = "brawl_gamepad"
    private const val KEY_OVERLAY_HIDDEN = "overlay_hidden_for_pad"

    /** The controller connected now, if any (no native code: the checklist calls it too). */
    fun find(context: Context): Pad? {
        val usb = context.getSystemService(UsbManager::class.java)
        if (usb?.deviceList?.values?.any { it.vendorId == NINTENDO_VID && it.productId == GC_ADAPTER_PID } == true)
            return Pad(Kind.GC_ADAPTER, "GameCube controller adapter")
        for (id in InputDevice.getDeviceIds()) {
            val d = InputDevice.getDevice(id) ?: continue
            if (d.isVirtual) continue
            if (Build.VERSION.SDK_INT >= 29 && !d.isExternal) continue  // the phone's own keys
            val s = d.sources
            val pad = (s and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (s and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
            if (pad) return Pad(Kind.GAMEPAD, d.name)
        }
        return null
    }

    /**
     * Before the game starts (Dolphin's folders ready, the base layer saved by the caller): the
     * on-screen controls for this start, then the controller in GameCube port 1.
     * [touchControls]: the touch controls setting (main menu), restored when the controller is gone.
     */
    fun setUp(context: Context, touchControls: Boolean, currentOverlay: Boolean): Pad? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pad = find(context)
        // BrawlControls puts port 1 back to a standard controller, so it goes first.
        when {
            pad != null -> {
                BrawlControls.apply(false)
                prefs.edit().putBoolean(KEY_OVERLAY_HIDDEN, true).apply()
            }
            prefs.getBoolean(KEY_OVERLAY_HIDDEN, false) -> {
                BrawlControls.apply(touchControls)
                prefs.edit().putBoolean(KEY_OVERLAY_HIDDEN, false).apply()
            }
            else -> BrawlControls.apply(currentOverlay)
        }
        if (pad == null) return null
        when (pad.kind) {
            Kind.GC_ADAPTER -> {
                NativeConfig.setInt(NativeConfig.LAYER_BASE, Settings.FILE_DOLPHIN, Settings.SECTION_INI_CORE, "SIDevice0", WIIU_ADAPTER)
                NativeConfig.save(NativeConfig.LAYER_BASE)
                Log.info("[BrawlGamepad] GameCube adapter: port 1 plays it")
            }
            Kind.GAMEPAD -> mapPort1(pad.name)
        }
        return pad
    }

    private fun mapPort1(name: String) {
        val device = ControllerInterface.getAllDeviceStrings().firstOrNull {
            it.startsWith("Android/") && it.substringAfter('/').substringAfter('/') == name
        }
        if (device == null) {
            Log.warning("[BrawlGamepad] '$name' is connected but Dolphin does not list it yet")
            return
        }
        val pad = EmulatedController.getGcPad(0)
        if (pad.getDefaultDevice() == device) {
            Log.info("[BrawlGamepad] port 1 is already $device: its mapping is kept")
            return
        }
        val dir = File(pad.getUserProfileDirectoryPath()).apply { mkdirs() }
        val profile = File(dir, "$PROFILE_NAME.ini")
        profile.writeText(profileText(device))
        pad.loadProfile(profile.path)
        MappingCommon.save()
        Log.info("[BrawlGamepad] port 1 mapped to $device (${profile.name})")
    }

    /** Android's names for a gamepad's controls (Dolphin's Android input backend). */
    private fun profileText(device: String): String = """
        [Profile]
        Device = $device
        Buttons/A = `Button A`
        Buttons/B = `Button X`
        Buttons/X = `Button B`
        Buttons/Y = `Button Y`
        Buttons/Z = `Button R1`
        Buttons/Start = `Start`
        Main Stick/Up = `Axis 1-`
        Main Stick/Down = `Axis 1+`
        Main Stick/Left = `Axis 0-`
        Main Stick/Right = `Axis 0+`
        C-Stick/Up = `Axis 14-`
        C-Stick/Down = `Axis 14+`
        C-Stick/Left = `Axis 11-`
        C-Stick/Right = `Axis 11+`
        Triggers/L = `Button L2` | `Button L1` | `Axis 17+` | `Axis 23+`
        Triggers/R = `Button R2` | `Axis 18+` | `Axis 22+`
        Triggers/L-Analog = `Axis 17+` | `Axis 23+`
        Triggers/R-Analog = `Axis 18+` | `Axis 22+`
        D-Pad/Up = `Up` | `Axis 16-`
        D-Pad/Down = `Down` | `Axis 16+`
        D-Pad/Left = `Left` | `Axis 15-`
        D-Pad/Right = `Right` | `Axis 15+`
    """.trimIndent() + "\n"
}
