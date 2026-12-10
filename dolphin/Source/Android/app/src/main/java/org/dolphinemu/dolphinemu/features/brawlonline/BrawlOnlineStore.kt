// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import android.content.Context
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.UUID

/** What the game is asked to do: the launcher's hand-off (docs/rooms-protocol.md), `join-room.json`. */
sealed class HandOff {
    data class JoinRoom(val code: String) : HandOff()
    data class Direct(val connectCode: String) : HandOff()
    data class Create(val isPrivate: Boolean = false) : HandOff()
    data class Queue(val queue: String) : HandOff()
}

data class GameStatus(val busy: Boolean, val screen: String?, val room: String?, val ageMs: Long)

/** The login and the files Dolphin watches in `<User>/Online/`, next to `user.json`. */
class BrawlOnlineStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("brawlonline", Context.MODE_PRIVATE)

    var sessionToken: String?
        get() = prefs.getString(KEY_TOKEN, null)
        set(value) = prefs.edit().putString(KEY_TOKEN, value).apply()

    var gamePath: String?
        get() = prefs.getString(KEY_GAME, null)
        set(value) = prefs.edit().putString(KEY_GAME, value).apply()

    /** The on-screen controls (Brawl Online's Touch controls switch); on unless turned off. */
    var touchControls: Boolean
        get() = prefs.getBoolean(KEY_TOUCH, true)
        set(value) = prefs.edit().putBoolean(KEY_TOUCH, value).apply()

    /** The online input delay setting (BrawlInputDelay); Automatic: Normal unless changed. */
    var inputDelay: Int
        get() = prefs.getInt(KEY_INPUT_DELAY, BrawlInputDelay.NORMAL)
        set(value) = prefs.edit().putInt(KEY_INPUT_DELAY, value).apply()

    /** A running game takes a changed input delay from its next frame (core: PollInputDelayRequest). */
    fun writeInputDelayRequest(setting: Int) {
        val o = JSONObject()
            .put("version", 1)
            .put("id", java.util.UUID.randomUUID().toString())
            .put("inputDelay", BrawlInputDelay.forGame(setting))
        writeAtomically(File(onlineDir(), "input-delay.json"), o.toString())
    }

    /** The signed-in player's uid (user.json), or null when signed out. */
    fun userUid(): String? = runCatching {
        JSONObject(File(onlineDir(), "user.json").readText()).optString("uid").takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun onlineDir(): File {
        // The directory Dolphin's native side uses (set when the main screen started).
        return File(DirectoryInitialization.getUserDirectory(), "Online").also { it.mkdirs() }
    }

    fun writeUserJson(user: UserJson) = writeAtomically(File(onlineDir(), "user.json"), user.toJson())

    /** Dolphin logs the player out when user.json goes away. */
    fun clearLogin() {
        sessionToken = null
        runCatching { File(onlineDir(), "user.json").delete() }
    }

    fun writeHandOff(request: HandOff) {
        val o = JSONObject().put("version", 1).put("id", UUID.randomUUID().toString())
        when (request) {
            is HandOff.JoinRoom -> o.put("code", request.code)
            is HandOff.Direct -> o.put("kind", "direct").put("connectCode", request.connectCode)
            is HandOff.Create -> {
                o.put("kind", "create")
                if (request.isPrivate)
                    o.put("public", false)
            }
            is HandOff.Queue -> o.put("kind", "queue").put("queue", request.queue)
        }
        o.put("createdAt", Instant.now().toString())
        writeAtomically(File(onlineDir(), "join-room.json"), o.toString(2))
    }

    /** The game's status file; null when there is none or it is unreadable. */
    fun readGameStatus(): GameStatus? = try {
        val o = JSONObject(File(onlineDir(), "game-status.json").readText())
        val state = o.getString("state")
        val age = System.currentTimeMillis() - Instant.parse(o.getString("updatedAt")).toEpochMilli()
        GameStatus(
            busy = state == "busy",
            screen = o.optString("screen").takeIf { it.isNotEmpty() },
            room = if (o.isNull("room")) null else o.optString("room").takeIf { it.isNotEmpty() },
            ageMs = age,
        )
    } catch (_: Exception) {
        null
    }

    /** A running game keeps writing its status; an old one is from a game that is gone. */
    fun isGameRunning(): Boolean = readGameStatus()?.let { it.ageMs <= STATUS_FRESH_MS } ?: false

    private fun writeAtomically(file: File, text: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file))
            throw java.io.IOException("Could not write ${file.name}")
    }

    companion object {
        private const val KEY_TOKEN = "sessionToken"
        private const val KEY_GAME = "gamePath"
        private const val KEY_TOUCH = "touchControls"
        private const val KEY_INPUT_DELAY = "input_delay"
        const val STATUS_FRESH_MS = 15_000L
    }
}
