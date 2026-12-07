// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class ApiException(val code: String, message: String, val status: Int = 0) : Exception(message)

data class UserJson(
    val uid: String,
    val playKey: String,
    val connectCode: String,
    val displayName: String,
    val latestVersion: String,
) {
    fun toJson(): String = JSONObject()
        .put("uid", uid)
        .put("playKey", playKey)
        .put("connectCode", connectCode)
        .put("displayName", displayName)
        .put("latestVersion", latestVersion)
        .toString(2)
}

data class Account(
    val displayName: String,
    val email: String,
    val emailVerified: Boolean,
    val emailVerificationRequired: Boolean,
    val connectCode: String?,
    val userJson: UserJson?,
)

data class Login(val sessionToken: String, val account: Account)

data class Room(
    val code: String,
    val host: String,
    val players: Int,
    val openSlots: Int,
    val mode: String,
    val inGame: Boolean,
    val joinable: Boolean,
    val name: String?,
    val names: List<String>,
)

data class RoomList(
    val online: Int,
    val rooms: List<Room>,
    val queuedUnranked: Int,
    val queuedRanked: Int,
    val queuedTwos: Int,
    val yourRoomCode: String?,
)

/** The accounts service (launcher/src/accounts/client.ts): blocking calls, run them off the main thread. */
class BrawlOnlineApi(private val baseUrl: String = DEFAULT_URL) {
    fun login(email: String, password: String): Login =
        parseLogin(request("POST", "/v1/auth/login", null, JSONObject().put("email", email).put("password", password)))

    fun signUp(email: String, password: String, displayName: String): Login =
        parseLogin(
            request(
                "POST", "/v1/auth/signup", null,
                JSONObject().put("email", email).put("password", password).put("displayName", displayName)
            )
        )

    fun me(token: String): Account = parseAccount(request("GET", "/v1/me", token))

    fun initNetplay(token: String, codeStart: String): Account =
        parseAccount(request("POST", "/v1/me/netplay", token, JSONObject().put("codeStart", codeStart)))

    fun resendVerification(token: String) {
        request("POST", "/v1/auth/verify-email/resend", token)
    }

    fun logout(token: String) {
        request("POST", "/v1/auth/logout", token)
    }

    fun rooms(token: String): RoomList {
        val o = request("GET", "/v1/rooms", token)
        val rooms = o.optJSONArray("rooms") ?: JSONArray()
        val queues = o.optJSONObject("queues")
        return RoomList(
            online = o.optInt("online"),
            rooms = (0 until rooms.length()).map { parseRoom(rooms.getJSONObject(it)) },
            queuedUnranked = queues?.optInt("unranked") ?: 0,
            queuedRanked = queues?.optInt("ranked") ?: 0,
            queuedTwos = queues?.optInt("twos") ?: 0,
            yourRoomCode = o.optJSONObject("yourRoom")?.optString("code")?.takeIf { it.isNotEmpty() },
        )
    }

    private fun parseRoom(o: JSONObject): Room {
        val names = o.optJSONArray("names") ?: JSONArray()
        return Room(
            code = o.getString("code"),
            host = o.optString("host"),
            players = o.optInt("players"),
            openSlots = o.optInt("openSlots"),
            mode = o.optString("mode"),
            inGame = o.optString("status") == "in-game",
            joinable = o.optBoolean("joinable"),
            name = if (o.isNull("name")) null else o.optString("name").takeIf { it.isNotEmpty() },
            names = (0 until names.length()).map { names.optString(it) },
        )
    }

    private fun parseLogin(o: JSONObject) =
        Login(o.getString("sessionToken"), parseAccount(o.getJSONObject("user")))

    private fun parseAccount(o: JSONObject): Account {
        val uj = o.optJSONObject("userJson")?.let {
            UserJson(
                it.getString("uid"), it.getString("playKey"), it.getString("connectCode"),
                it.getString("displayName"), it.optString("latestVersion")
            )
        }
        return Account(
            displayName = o.optString("displayName"),
            email = o.optString("email"),
            emailVerified = o.optBoolean("emailVerified"),
            emailVerificationRequired = o.optBoolean("emailVerificationRequired"),
            connectCode = if (o.isNull("connectCode")) null else o.optString("connectCode"),
            userJson = uj,
        )
    }

    private fun request(method: String, path: String, token: String?, body: JSONObject? = null): JSONObject {
        val conn = URL(baseUrl + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "BrawlOnlineAndroid")
            if (token != null)
                conn.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (status !in 200..299)
                throw parseError(status, text)
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } catch (e: IOException) {
            throw ApiException("network", "Could not reach the account server (${e.message}).")
        } finally {
            conn.disconnect()
        }
    }

    private fun parseError(status: Int, text: String): ApiException {
        try {
            val err = JSONObject(text).optJSONObject("error")
            if (err != null && err.has("message"))
                return ApiException(err.optString("code", "error"), err.getString("message"), status)
        } catch (_: Exception) {
            // Not JSON: a plain-text rejection.
        }
        val message = text.trim().takeIf { it.isNotEmpty() && it.length < 300 }
            ?: "Account server error (HTTP $status)."
        return ApiException(if (status == 401) "unauthorized" else "error", message, status)
    }

    companion object {
        const val DEFAULT_URL = "https://brawlonline.net"
        private const val TIMEOUT_MS = 15000
    }
}
