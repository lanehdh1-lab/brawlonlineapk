// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.dolphinemu.dolphinemu.utils.Log

/**
 * The update check on Dolphin's main screen: once per app start, when the desktop launchers are on
 * a newer Brawl Online than this app and the phone build for it is published, the update downloads
 * at once behind "Downloading new update, please wait", is checked (same key, newer, the desktop's
 * version) and handed to Android's installer, which asks to install it.
 */
object BrawlMainUpdate {
    /** The check ran (or the player said Later) in this app start. */
    private var done = false
    private var running = false

    /** MainActivity.onResume. */
    fun onMainScreen(activity: AppCompatActivity) {
        if (done || running) return
        running = true
        activity.lifecycleScope.launch {
            try {
                val check = withContext(Dispatchers.IO) { BrawlUpdater.check() }
                Log.info("[BrawlUpdater] main screen check: $check (this app ${BrawlUpdater.installedVersion()})")
                if (check is BrawlUpdater.Check.Ready) update(activity, check) else done = true
            } catch (e: CancellationException) {
                throw e  // the screen closed: the next main screen checks again
            } catch (e: Exception) {
                done = true
                Log.warning("[BrawlUpdater] main screen check failed: $e")
            } finally {
                running = false
            }
        }
    }

    private suspend fun update(activity: AppCompatActivity, check: BrawlUpdater.Check.Ready) {
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            // Not done: back from Android's setting, the main screen checks again.
            MaterialAlertDialogBuilder(activity)
                .setTitle(if (check.app != null) "App update ${check.app} is out" else "Brawl Online ${check.desktop} is out")
                .setMessage("To update, allow Brawl Online to install updates: tap Open setting, turn on \"Allow from this source\", then come back.")
                .setCancelable(false)
                .setPositiveButton("Open setting") { _, _ ->
                    runCatching {
                        activity.startActivity(
                            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
                        )
                    }
                }
                .setNegativeButton("Later") { _, _ -> done = true }
                .show()
            return
        }
        done = true

        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val text = TextView(activity).apply { text = "Downloading new update, please wait…" }
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; isIndeterminate = true }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(text)
            addView(bar)
        }
        val dialog: AlertDialog = MaterialAlertDialogBuilder(activity)
            .setTitle(if (check.app != null) "Updating the app to ${check.app}" else "Updating to Brawl Online ${check.desktop}")
            .setView(body)
            .setCancelable(false)
            .show()

        try {
            val apk = withContext(Dispatchers.IO) {
                val file = BrawlUpdater.download(activity.applicationContext, check.apkUrl) { pct ->
                    activity.runOnUiThread {
                        bar.isIndeterminate = false
                        bar.progress = pct
                        text.text = "Downloading new update, please wait… $pct%"
                    }
                }
                try {
                    BrawlUpdater.verify(activity.applicationContext, file, check.desktop)
                } catch (e: BrawlUpdater.UpdateFailed) {
                    file.delete()
                    throw e
                }
                file
            }
            text.text = "Download complete. Tap Update (or Install) on Android's prompt."
            bar.isIndeterminate = false
            bar.progress = 100
            withContext(Dispatchers.IO) {
                BrawlUpdater.install(activity.applicationContext, apk, check.desktop, startGameAfter = false)
            }
            dialog.dismiss()
        } catch (e: CancellationException) {
            dialog.dismiss()
            done = false
            throw e
        } catch (e: Exception) {
            dialog.dismiss()
            Log.warning("[BrawlUpdater] main screen update failed: $e")
            MaterialAlertDialogBuilder(activity)
                .setTitle("Update not installed")
                .setMessage(e.message ?: e.javaClass.simpleName)
                .setPositiveButton("Try again") { _, _ ->
                    done = false
                    onMainScreen(activity)
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }
}
