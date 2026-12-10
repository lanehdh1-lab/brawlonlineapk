// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * The Brawl Online screen's connection line: Wi-Fi or cellular and the round trip to the match
 * server, rated good, fair or poor. Runs off the main thread.
 */
object BrawlReadiness {
    enum class Level { OK, WARN, BAD, UNKNOWN }
    data class Line(val level: Level, val title: String, val detail: String)

    fun check(context: Context): List<Line> =
        listOf(runCatching { connection(context) }.getOrElse { Line(Level.UNKNOWN, "Connection", "Could not check") })

    private fun connection(context: Context): Line {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            ?: return Line(Level.BAD, "Connection", "Offline")
        val type = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
            else -> "Connected"
        }
        val ping = pingMs()
        val ms = ping ?: webMs()
        val to = if (ping != null) "to the match server" else "to brawlonline.net"
        val cellular = type == "Cellular"
        val level = when {
            ms == null -> Level.UNKNOWN
            ms > 150 -> Level.BAD
            ms > 80 || cellular -> Level.WARN
            else -> Level.OK
        }
        val advice = when {
            ms != null && ms > 150 -> ": expect lag; Input delay Smooth can help"
            cellular -> ": Wi-Fi is steadier for matches"
            else -> ""
        }
        return Line(level, "Connection", "$type, ${ms?.let { "$it ms $to" } ?: "ping unknown"}$advice")
    }

    /** The round trip to the matchmaking server, by Android's ping (the server's game traffic is UDP). */
    private fun pingMs(): Int? {
        val p = ProcessBuilder("ping", "-c", "4", "-i", "0.3", "-W", "2", "mm.brawlonline.net")
            .redirectErrorStream(true).start()
        if (!p.waitFor(6, TimeUnit.SECONDS)) { p.destroy(); return null }
        val out = p.inputStream.bufferedReader().readText()
        // "rtt min/avg/max/mdev = 31.2/35.4/40.1/3.0 ms"
        return Regex("""= [0-9.]+/([0-9.]+)/""").find(out)?.groupValues?.get(1)?.toDoubleOrNull()?.toInt()
    }

    /** When ping is not allowed: a second small request to the website, its connection already open. */
    private fun webMs(): Int? {
        fun once(): Long {
            val start = System.nanoTime()
            val c = URL("https://brawlonline.net/updates/launcher/latest.yml").openConnection() as HttpURLConnection
            c.connectTimeout = 5000; c.readTimeout = 5000; c.requestMethod = "HEAD"
            c.responseCode
            // Not disconnected: the second request reuses the connection, so it times one round trip.
            return (System.nanoTime() - start) / 1_000_000
        }
        return runCatching { once(); once().toInt() }.getOrNull()
    }
}
