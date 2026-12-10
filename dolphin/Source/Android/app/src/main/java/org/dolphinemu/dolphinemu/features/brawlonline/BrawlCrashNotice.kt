// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.dolphinemu.dolphinemu.features.brawlonline.setup.BrawlDiagnostics
import org.dolphinemu.dolphinemu.features.brawlonline.setup.BrawlSetupInstaller
import org.dolphinemu.dolphinemu.utils.AfterDirectoryInitializationRunner
import org.dolphinemu.dolphinemu.utils.Log
import java.text.DateFormat
import java.util.Date

/**
 * After the app crashed or froze, the next visit to Dolphin's main screen says so and offers to
 * save the diagnostic report, which holds Android's record of the crash with its backtraces
 * (BrawlDiagnostics, BrawlTombstone). It only asks: the app starts as always, so a crash notice can
 * never be what stops the app from opening. Each crash is offered once.
 */
object BrawlCrashNotice {
    private const val PREFS = "brawl_crash_notice"
    private const val KEY_SEEN = "seen_exit_time"
    const val REPORT_NAME = "brawl-online-report.txt"

    /** MainActivity.onResume: shows the notice and returns true when the last run crashed. */
    fun showIfNeeded(activity: AppCompatActivity, saveReport: ActivityResultLauncher<String>, after: () -> Unit): Boolean {
        val crash = runCatching { newCrash(activity) }.getOrNull() ?: return false
        val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(crash.timestamp))
        val what = if (crash.reason == ApplicationExitInfo.REASON_ANR) "froze and was closed" else "closed unexpectedly"
        MaterialAlertDialogBuilder(activity)
            .setTitle("Brawl Online $what")
            .setMessage(
                "This happened at $time. Save a diagnostic report and send it, so it can be fixed. " +
                    "It holds what the app was doing when it stopped."
            )
            .setPositiveButton("Save report") { _, _ -> saveReport.launch(REPORT_NAME) }
            .setNegativeButton("Not now") { _, _ -> after() }
            .setOnCancelListener { after() }
            .show()
        return true
    }

    /** The Save report file the player picked: written once Dolphin's folders are ready. */
    fun saveReport(activity: AppCompatActivity, uri: Uri?) {
        if (uri == null) return
        AfterDirectoryInitializationRunner().runWithLifecycle(activity) {
            activity.lifecycleScope.launch {
                val result = runCatching {
                    withContext(Dispatchers.IO) {
                        val text = BrawlDiagnostics.report(activity.applicationContext, BrawlSetupInstaller(activity.applicationContext))
                        activity.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) }
                    }
                }
                result.exceptionOrNull()?.let { Log.warning("[BrawlCrashNotice] report not saved: $it") }
                Toast.makeText(
                    activity,
                    if (result.isSuccess) "Report saved. Send that file." else "Could not save the report: ${result.exceptionOrNull()?.message}",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /**
     * The newest crash or freeze of this app not offered yet. The first time this runs (a fresh
     * install, or the update that brought it) older ones are only noted: they were before it.
     */
    private fun newCrash(context: Context): ApplicationExitInfo? {
        if (Build.VERSION.SDK_INT < 30) return null
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val am = context.getSystemService(ActivityManager::class.java)
        val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, 8)
        val newest = exits.maxOfOrNull { it.timestamp } ?: 0L
        if (!prefs.contains(KEY_SEEN)) {
            prefs.edit { putLong(KEY_SEEN, newest) }
            return null
        }
        val seen = prefs.getLong(KEY_SEEN, 0L)
        val crash = exits
            .filter {
                it.timestamp > seen && (it.reason == ApplicationExitInfo.REASON_CRASH ||
                    it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                    it.reason == ApplicationExitInfo.REASON_ANR)
            }
            .maxByOrNull { it.timestamp }
        if (newest > seen) prefs.edit { putLong(KEY_SEEN, newest) }
        return crash
    }
}
