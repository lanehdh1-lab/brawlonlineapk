// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import android.app.Activity
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * The desktop launcher's Play buttons, inside the running game (the emulation screen's menu).
 *
 * On desktop the launcher sits beside a game that keeps running: Play unranked / ranked / 2v2,
 * Create room and a room code each write `<User>/Online/join-room.json`, and the running game
 * picks it up and goes to that character select itself (launcher/src/dolphin/room_handoff.ts;
 * core Rooms.cpp PollJoinRequest). Opening the Brawl Online screen instead pauses the game (it
 * loses its surface), so these write the same request without leaving the game: it never stops,
 * the server never sees it stop, and the request is taken at once, as on desktop.
 *
 * A request is only taken where the desktop's is: the game on its menus, an idle online character
 * select or a room. In a match or a search the game answers it as busy; that is said here first.
 */
object BrawlInGameMenu {
    private val ROOM_CODE = Regex("^[A-Z]{4}$")
    private val CONNECT_CODE = Regex("^[A-Z0-9]{1,8}#[0-9]{1,6}$")

    fun show(activity: Activity) {
        val store = BrawlOnlineStore(activity)
        val items = arrayOf(
            "Unranked", "Ranked", "2v2",
            "Create room", "Create private room", "Join a room or Direct (code)…",
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle("Brawl Online")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> send(activity, store, HandOff.Queue("unranked"))
                    1 -> send(activity, store, HandOff.Queue("ranked"))
                    2 -> send(activity, store, HandOff.Queue("twos"))
                    3 -> send(activity, store, HandOff.Create(false))
                    4 -> send(activity, store, HandOff.Create(true))
                    5 -> askCode(activity, store)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun askCode(activity: Activity, store: BrawlOnlineStore) {
        val input = EditText(activity).apply {
            hint = "Room (KFQB) or connect code (ABCD#123)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("Join")
            .setView(input)
            .setPositiveButton("Go") { _, _ ->
                val code = input.text.toString().trim().uppercase()
                when {
                    ROOM_CODE.matches(code) -> send(activity, store, HandOff.JoinRoom(code))
                    CONNECT_CODE.matches(code) -> send(activity, store, HandOff.Direct(code))
                    else -> toast(activity, "Enter a room code (KFQB) or a connect code (ABCD#123).")
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun send(activity: Activity, store: BrawlOnlineStore, request: HandOff) {
        val status = store.readGameStatus()
        if (status?.busy == true) {
            toast(activity, "The game is busy (a match or a search). Go back to its menus first.")
            return
        }
        runCatching { store.writeHandOff(request) }
            .onSuccess { toast(activity, "Sent to the game.") }
            .onFailure { toast(activity, "Could not send it: ${it.message}") }
    }

    private fun toast(activity: Activity, text: String) =
        Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
}
