// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.edit
import org.dolphinemu.dolphinemu.BuildConfig
import org.dolphinemu.dolphinemu.utils.Log
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Keeps the phone on the desktop's Brawl Online release. The servers turn away any client that is
 * not the current release ("Close Dolphin and update to 0.2.x"), so before Brawl Online starts
 * this compares the desktop launchers' version (their update feed) with this app's. When the app
 * is behind and the matching APK is published (the android-track workflow builds one within the
 * hour), it downloads it, checks it as the release workflow does (complete, signed with this
 * app's key, a higher versionCode, the desktop's version) and installs it. The updated app opens
 * Brawl Online and starts the game by itself ([BrawlUpdateReceiver], [consumeLaunchAfterUpdate]).
 */
object BrawlUpdater {
    private const val FEED = "https://brawlonline.net/updates/launcher/latest.yml"
    private const val RELEASE = "https://api.github.com/repos/lanehdh1-lab/brawlonlineapk/releases/tags/android-latest"
    private const val APK_NAME = "brawlonline-android.apk"
    private const val PREFS = "brawl_updater"
    private const val KEY_LAUNCH_AFTER = "launch_after_update_version"
    const val ACTION_INSTALL_STATUS = "net.brawlonline.android.UPDATE_INSTALL_STATUS"

    sealed class Check {
        object UpToDate : Check()
        /** Desktop moved on; the phone build for it is not published yet. */
        data class Building(val desktop: String) : Check()
        /** [app]: set when it is a newer build of the app for the same Brawl Online (its app version). */
        data class Ready(val desktop: String, val apkUrl: String, val app: String? = null) : Check()
        /** Could not tell (offline, a server down): play on. */
        data class Unknown(val why: String) : Check()
    }

    class UpdateFailed(message: String) : Exception(message)

    /** This app's Brawl Online version ("0.2.36" of versionName "0.2.36-debug"). */
    fun installedVersion(): String = BuildConfig.VERSION_NAME.removePrefix("v").substringBefore('-')

    fun check(): Check = try {
        val desktop = desktopVersion() ?: return Check.Unknown("no version in the desktop feed")
        val newerBrawl = isNewer(desktop, installedVersion())
        val release = JSONObject(httpText(RELEASE))
        val body = release.optString("body")
        fun field(name: String) = Regex("(?m)^\\s*$name:\\s*(\\S+)\\s*$").find(body)?.groupValues?.get(1)
        val published = field("version")
        val assets = release.optJSONArray("assets")
        var url: String? = null
        for (i in 0 until (assets?.length() ?: 0)) {
            val a = assets!!.getJSONObject(i)
            if (a.optString("name") == APK_NAME) url = a.optString("browser_download_url")
        }
        when {
            newerBrawl && published == desktop && url != null -> Check.Ready(desktop, url)
            newerBrawl -> Check.Building(desktop)
            // The same Brawl Online: a newer build of the app itself (the release notes' versionCode).
            published == desktop && url != null &&
                (field("versionCode")?.toLongOrNull() ?: 0L) > BuildConfig.VERSION_CODE.toLong() ->
                Check.Ready(desktop, url, app = field("app") ?: "new build")
            else -> Check.UpToDate
        }
    } catch (e: Exception) {
        Log.warning("[BrawlUpdater] check failed: $e")
        Check.Unknown(e.message ?: e.javaClass.simpleName)
    }

    private fun desktopVersion(): String? =
        Regex("(?m)^version:\\s*['\"]?([0-9]+\\.[0-9]+\\.[0-9]+)").find(httpText(FEED))?.groupValues?.get(1)

    /** a > b, comparing dotted numbers. */
    fun isNewer(a: String, b: String): Boolean {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "BrawlOnlineAndroid/${installedVersion()}")
            setRequestProperty("Accept", "application/vnd.github+json, text/yaml, */*")
        }

    private fun httpText(url: String): String {
        val c = open(url)
        try {
            if (c.responseCode !in 200..299) throw UpdateFailed("$url answered ${c.responseCode}")
            return c.inputStream.bufferedReader().readText()
        } finally {
            c.disconnect()
        }
    }

    /** Downloads the APK into the cache; [progress] gets whole percents. */
    fun download(context: Context, url: String, progress: (Int) -> Unit): File {
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        val file = File(dir, APK_NAME)
        file.delete()
        val c = open(url)
        try {
            if (c.responseCode !in 200..299) throw UpdateFailed("The update download answered ${c.responseCode}.")
            val total = c.contentLengthLong
            var done = 0L
            var shown = -1
            c.inputStream.use { input ->
                file.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                            if (pct != shown) { shown = pct; progress(pct) }
                        }
                    }
                }
            }
            if (total > 0 && done != total) throw UpdateFailed("The update download stopped early ($done of $total bytes).")
        } finally {
            c.disconnect()
        }
        return file
    }

    /** The release workflow's checks, on the phone: complete, same signer, newer, desktop's version. */
    fun verify(context: Context, apk: File, desktop: String) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        val archive = pm.getPackageArchiveInfo(apk.path, flags)
            ?: throw UpdateFailed("The downloaded update is not a complete APK.")
        val self = pm.getPackageInfo(context.packageName, flags)
        if (archive.packageName != context.packageName)
            throw UpdateFailed("The downloaded update is a different app (${archive.packageName}).")
        if (signers(archive) != signers(self) || signers(self).isEmpty())
            throw UpdateFailed("The downloaded update is not signed with this app's key; not installed.")
        if (versionCode(archive) <= versionCode(self))
            throw UpdateFailed("The downloaded update is not newer than this app (versionCode ${versionCode(archive)}).")
        val name = archive.versionName?.removePrefix("v")?.substringBefore('-')
        if (name != desktop)
            throw UpdateFailed("The downloaded update is Brawl Online $name, not $desktop.")
    }

    private fun signers(info: PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners
        else @Suppress("DEPRECATION") info.signatures
        return sigs.orEmpty().map { s ->
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun versionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()

    /** False (and Android's setting opened) when this app may not install updates yet. */
    fun canInstall(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()) return true
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        return false
    }

    /**
     * Hands the APK to Android's installer; Android asks the player to confirm. [startGameAfter]:
     * the updated app goes straight into the game (Brawl Online's Start); otherwise it opens as usual.
     */
    fun install(context: Context, apk: File, version: String, startGameAfter: Boolean = true) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            if (startGameAfter) putString(KEY_LAUNCH_AFTER, version) else remove(KEY_LAUNCH_AFTER)
        }
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            apk.inputStream().use { input ->
                session.openWrite(APK_NAME, 0, apk.length()).use { out ->
                    input.copyTo(out)
                    session.fsync(out)
                }
            }
            val intent = Intent(context, BrawlUpdateReceiver::class.java).setAction(ACTION_INSTALL_STATUS)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            session.commit(PendingIntent.getBroadcast(context, id, intent, flags).intentSender)
        }
    }

    /**
     * True once, in the updated app, when an update started from Brawl Online was just installed:
     * the caller opens Brawl Online and starts the game.
     */
    fun consumeLaunchAfterUpdate(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val wanted = prefs.getString(KEY_LAUNCH_AFTER, null) ?: return false
        if (isNewer(wanted, installedVersion())) return false  // not installed (yet)
        prefs.edit { remove(KEY_LAUNCH_AFTER) }
        return true
    }

    /** An update started from Brawl Online's Start is now installed and the game not started yet. */
    fun hasLaunchAfterUpdate(context: Context): Boolean {
        val wanted = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAUNCH_AFTER, null)
        return wanted != null && !isNewer(wanted, installedVersion())
    }

    fun clearLaunchAfterUpdate(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { remove(KEY_LAUNCH_AFTER) }
}

/**
 * Android's answers about the update: the confirmation it wants shown, a failure, and (in the
 * updated app) "this app was replaced", which opens Brawl Online and starts the game again.
 */
class BrawlUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            BrawlUpdater.ACTION_INSTALL_STATUS -> {
                when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        @Suppress("DEPRECATION")
                        val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                        runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    }
                    PackageInstaller.STATUS_SUCCESS -> Unit  // this process is replaced; see below
                    else -> {
                        BrawlUpdater.clearLaunchAfterUpdate(context)
                        val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "cancelled"
                        Log.warning("[BrawlUpdater] install failed: $msg")
                        android.widget.Toast.makeText(context, "Update not installed: $msg", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // Only an update started from Brawl Online's Start (not an APK installed by hand).
                if (!BrawlUpdater.hasLaunchAfterUpdate(context)) return
                // Android may refuse to open a screen from here (background start limits); then
                // the flag stays and the next open of the app goes straight into the game.
                runCatching {
                    context.startActivity(
                        Intent(context, BrawlOnlineActivity::class.java)
                            .putExtra(BrawlOnlineActivity.EXTRA_START_GAME, true)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
        }
    }
}
