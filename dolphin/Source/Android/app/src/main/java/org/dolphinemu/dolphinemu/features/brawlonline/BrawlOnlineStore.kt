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

    /** The game's scene (`scBoot`, `scSelctCharacter`...) from a status that is still being written, else null. */
    fun freshScene(): String? = try {
        val o = JSONObject(File(onlineDir(), "game-status.json").readText())
        val age = System.currentTimeMillis() - Instant.parse(o.getString("updatedAt")).toEpochMilli()
        if (age <= STATUS_FRESH_MS) {
            // JSON null (the game has no scene yet) is "no scene", not the text "null".
            if (o.isNull("scene")) "" else o.optString("scene", "")
        } else {
            null
        }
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
        const val STATUS_FRESH_MS = 15_000L
    }
}
