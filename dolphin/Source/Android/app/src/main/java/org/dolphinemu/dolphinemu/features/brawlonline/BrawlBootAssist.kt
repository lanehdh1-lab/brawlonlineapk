// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.dolphinemu.dolphinemu.NativeLibrary
import org.dolphinemu.dolphinemu.features.input.model.InputOverrider

/**
 * Brawl starts with a screen that waits for a Wii Remote's A ("Press A to continue"), and the
 * on-screen buttons are a GameCube pad. This presses the emulated Wii Remote 1's A for the player
 * while the game boots (as the harness does for its tests: harness/ppharness boot_to_css), and
 * stops as soon as the game's own scene is past the boot, so nothing is pressed in its menus.
 */
object BrawlBootAssist {
    private val BOOT_SCENES = setOf("", "scBoot", "scStrap")
    private const val START_WAIT_MS = 60_000L
    private const val ASSIST_MS = 180_000L

    private var job: Job? = null

    fun start(scope: CoroutineScope, store: BrawlOnlineStore) {
        job?.cancel()
        job = scope.launch(Dispatchers.Default) {
            val startDeadline = System.currentTimeMillis() + START_WAIT_MS
            while (!NativeLibrary.IsRunning()) {
                if (System.currentTimeMillis() > startDeadline)
                    return@launch
                delay(500)
            }
            InputOverrider.registerWii(0)
            try {
                val end = System.currentTimeMillis() + ASSIST_MS
                while (NativeLibrary.IsRunning() && System.currentTimeMillis() < end) {
                    val scene = store.freshScene()
                    if (scene != null && scene !in BOOT_SCENES)
                        break
                    InputOverrider.setControlState(0, InputOverrider.ControlId.WIIMOTE_A_BUTTON, 1.0)
                    delay(150)
                    InputOverrider.setControlState(0, InputOverrider.ControlId.WIIMOTE_A_BUTTON, 0.0)
                    delay(600)
                }
            } finally {
                runCatching { InputOverrider.clearControlState(0, InputOverrider.ControlId.WIIMOTE_A_BUTTON) }
                runCatching { InputOverrider.unregisterWii(0) }
            }
        }
    }
}
