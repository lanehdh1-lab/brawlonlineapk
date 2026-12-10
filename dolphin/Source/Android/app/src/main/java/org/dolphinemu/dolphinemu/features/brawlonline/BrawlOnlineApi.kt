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

/** A rank as the server names it (`gold`, division 2): "Gold 2". */
data class Rank(val tier: String, val division: Int?) {
    val label: String get() = tier.replaceFirstChar { it.uppercase() } + (division?.let { " $it" } ?: "")
}

/** A player's Ranked standing (GET /v1/profiles/{id} `ranked`). */
data class RankedStats(
    val rank: Rank?,
    val rating: Double?,
    val setsPlayed: Int,
    val setsToPlace: Int,
    val wins: Int,
    val losses: Int,
    val position: Long?,
    val rankedPlayers: Long,
)

data class PlayerProfile(
    val displayName: String,
    val connectCode: String,
    val ranked: RankedStats,
    val mains: List<String>,
    val link: String?,
)

data class LeaderRow(
    val position: Long,
    val uid: String,
    val displayName: String,
    val connectCode: String,
    val rating: Double,
    val wins: Int,
    val losses: Int,
    val rank: Rank?,
)

data class LeaderPage(val entries: List<LeaderRow>, val next: String?, val total: Long)

data class MatchPlayer(
    val uid: String,
    val displayName: String,
    val connectCode: String,
    val wins: Int,
    val ratingChange: Double?,
    val team: Int?,
)

/** One match of the player's history (GET /v1/me/matches). */
data class MatchItem(
    val id: String,
    /** ranked, unranked, direct, room or twos */
    val mode: String,
    /** ISO time, UTC */
    val createdAt: String,
    val ranked: Boolean,
    val status: String,
    val players: List<MatchPlayer>,
    val winner: String?,
)

data class MatchPage(val matches: List<MatchItem>, val next: String?)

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

    /** A player's profile (uid or connect code); public. */
    fun profile(id: String, token: String?): PlayerProfile {
        val o = request("GET", "/v1/profiles/" + java.net.URLEncoder.encode(id, "UTF-8"), token)
        val mains = o.optJSONArray("mains")
        return PlayerProfile(
            displayName = o.optString("displayName"),
            connectCode = o.optString("connectCode"),
            ranked = parseRanked(o.optJSONObject("ranked") ?: JSONObject()),
            mains = (0 until (mains?.length() ?: 0)).map { mains!!.getString(it) },
            link = o.optString("link").takeIf { it.isNotEmpty() && !o.isNull("link") },
        )
    }

    /** The Ranked leaderboard (Project+), best first; [after] is the previous page's `next`. */
    fun leaderboard(after: String?): LeaderPage {
        val query = "?limit=50" + (after?.let { "&after=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "")
        val o = request("GET", "/v1/ranked/leaderboard$query", null)
        val list = o.optJSONArray("entries")
        val rows = (0 until (list?.length() ?: 0)).map {
            val e = list!!.getJSONObject(it)
            LeaderRow(
                position = e.optLong("position"),
                uid = e.optString("uid"),
                displayName = e.optString("displayName"),
                connectCode = e.optString("connectCode"),
                rating = e.optDouble("rating"),
                wins = e.optInt("wins"),
                losses = e.optInt("losses"),
                rank = parseRank(e.optJSONObject("rank")),
            )
        }
        return LeaderPage(rows, o.optString("next").takeIf { it.isNotEmpty() && !o.isNull("next") }, o.optLong("total"))
    }

    /** The signed-in player's matches, newest first; [before] is the previous page's `next`. */
    fun matches(token: String, before: String?): MatchPage {
        val query = "?limit=20" + (before?.let { "&before=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "")
        val o = request("GET", "/v1/me/matches$query", token)
        val list = o.optJSONArray("matches")
        val items = (0 until (list?.length() ?: 0)).map {
            val m = list!!.getJSONObject(it)
            val ps = m.optJSONArray("players")
            MatchItem(
                id = m.optString("matchId"),
                mode = m.optString("mode"),
                createdAt = m.optString("createdAt"),
                ranked = m.optBoolean("ranked"),
                status = m.optString("status"),
                players = (0 until (ps?.length() ?: 0)).map { i ->
                    val p = ps!!.getJSONObject(i)
                    MatchPlayer(
                        uid = p.optString("uid"),
                        displayName = p.optString("displayName"),
                        connectCode = p.optString("connectCode"),
                        wins = p.optInt("wins"),
                        ratingChange = if (p.isNull("ratingChange") || !p.has("ratingChange")) null else p.optDouble("ratingChange"),
                        team = if (p.isNull("team") || !p.has("team")) null else p.optInt("team"),
                    )
                },
                winner = if (m.isNull("winner") || !m.has("winner")) null else m.optString("winner"),
            )
        }
        return MatchPage(items, o.optString("next").takeIf { it.isNotEmpty() && !o.isNull("next") })
    }

    private fun parseRank(o: JSONObject?): Rank? {
        if (o == null) return null
        val tier = o.optString("tier").takeIf { it.isNotEmpty() } ?: return null
        return Rank(tier, if (o.isNull("division") || !o.has("division")) null else o.optInt("division"))
    }

    private fun parseRanked(o: JSONObject) = RankedStats(
        rank = if (o.isNull("rank")) null else parseRank(o.optJSONObject("rank")),
        rating = if (o.isNull("rating") || !o.has("rating")) null else o.optDouble("rating"),
        setsPlayed = o.optInt("setsPlayed"),
        setsToPlace = o.optInt("setsToPlace"),
        wins = o.optInt("wins"),
        losses = o.optInt("losses"),
        position = if (o.isNull("position") || !o.has("position")) null else o.optLong("position"),
        rankedPlayers = o.optLong("rankedPlayers"),
    )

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
