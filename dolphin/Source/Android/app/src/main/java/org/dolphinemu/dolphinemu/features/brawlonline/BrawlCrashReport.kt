// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import android.app.Activity
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.edit
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * Catches a crash that happens before the app can show anything (Dolphin's startup work runs while
 * the splash screen is up, so a crash there is a black screen and Android's "closed because this
 * app has a bug", and the diagnostic report can never be reached). Runs in DolphinApplication
 * before Dolphin's native library loads: when the app's last run ended in a crash, the next start
 * opens [BrawlCrashActivity] (plain Android views, no native code) with the crash: Android's record
 * of it, the native crash's thread backtraces (its tombstone), a Java crash's stack, and the end
 * of the app's log. Dolphin is not started until the player chooses to.
 */
object BrawlCrashReport {
    private const val PREFS = "brawl_crash"
    private const val KEY_SEEN = "seen_exit_time"
    private const val KEY_SKIP_ONCE = "skip_once"
    private const val JAVA_CRASH_FILE = "last-java-crash.txt"

    /** Set in DolphinApplication.onCreate: the report to show instead of starting Dolphin. */
    @JvmStatic
    var pending: String? = null
        private set

    /** DolphinApplication.onCreate, first thing. */
    @JvmStatic
    fun onAppStart(context: Context) {
        installJavaHandler(context)
        pending = runCatching { findCrash(context) }.getOrNull()
    }

    private fun installJavaHandler(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching {
                val sw = StringWriter()
                e.printStackTrace(PrintWriter(sw))
                File(context.filesDir, JAVA_CRASH_FILE).writeText(
                    "Java crash on thread '${thread.name}' at ${java.time.Instant.now()}\n$sw"
                )
            }
            previous?.uncaughtException(thread, e)
        }
    }

    private fun findCrash(context: Context): String? {
        if (Build.VERSION.SDK_INT < 30) return null
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_SKIP_ONCE, false)) {
            prefs.edit { putBoolean(KEY_SKIP_ONCE, false) }
            return null
        }
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val last = am.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull() ?: return null
        val crashed = last.reason == ApplicationExitInfo.REASON_CRASH ||
            last.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
            last.reason == ApplicationExitInfo.REASON_ANR
        if (!crashed || last.timestamp <= prefs.getLong(KEY_SEEN, 0)) return null
        prefs.edit { putLong(KEY_SEEN, last.timestamp) }

        val out = StringBuilder()
        out.appendLine("Brawl Online crash report")
        val version = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).let { "${it.versionName} (${it.longVersionCode})" }
        }.getOrDefault("?")
        out.appendLine("App $version, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
        out.appendLine("Crash: ${java.time.Instant.ofEpochMilli(last.timestamp)} pid ${last.pid} ${reasonName(last.reason)} status ${last.status} importance ${last.importance}")
        out.appendLine("Android says: ${last.description ?: ""}")
        out.appendLine()

        File(context.filesDir, JAVA_CRASH_FILE).takeIf { it.exists() && it.lastModified() >= last.timestamp - 60_000 }?.let {
            out.appendLine("== Java crash ==")
            out.appendLine(it.readText().take(20_000))
            out.appendLine()
        }
        if (last.reason == ApplicationExitInfo.REASON_CRASH_NATIVE && Build.VERSION.SDK_INT >= 31) {
            val tombstone = runCatching { last.traceInputStream?.use { it.readBytes() } }.getOrNull()
            out.appendLine("== Native crash (tombstone) ==")
            out.appendLine(if (tombstone != null) Tombstone.describe(tombstone) else "(Android kept no tombstone)")
            out.appendLine()
        } else if (last.reason == ApplicationExitInfo.REASON_ANR) {
            val trace = runCatching { last.traceInputStream?.bufferedReader()?.readText() }.getOrNull()
            out.appendLine("== Freeze (ANR) traces ==")
            out.appendLine(trace?.take(30_000) ?: "(none)")
            out.appendLine()
        }
        out.appendLine("== End of this app's log before the crash ==")
        runCatching {
            ProcessBuilder("logcat", "-d", "-v", "time", "-t", "3000").redirectErrorStream(true).start()
                .inputStream.bufferedReader().readLines()
                .filter { " ${last.pid})" in it || "(${last.pid})" in it }
                .takeLast(400)
                .forEach { out.appendLine(it.take(400)) }
        }
        return out.toString()
    }

    private fun reasonName(reason: Int) = when (reason) {
        ApplicationExitInfo.REASON_CRASH -> "CRASH (Java)"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH (native)"
        ApplicationExitInfo.REASON_ANR -> "FROZE (ANR)"
        else -> "reason $reason"
    }

    /** "Start the app anyway": the next start runs Dolphin even if it crashes again. */
    fun continueAnyway(activity: Activity) {
        pending = null
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) { putBoolean(KEY_SKIP_ONCE, true) }
        val launch = activity.packageManager.getLaunchIntentForPackage(activity.packageName)
        activity.finishAffinity()
        if (launch != null) activity.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        // A fresh process, so Dolphin starts from the beginning.
        Process.killProcess(Process.myPid())
    }

    /**
     * Reads Android's tombstone (tombstone.proto, protobuf): the signal, the abort message, the
     * cause, and every thread's backtrace (crashing thread first) as "#nn pc <rel_pc> <file>
     * (<function>+<offset>) BuildId: <id>".
     */
    private object Tombstone {
        private class Reader(val b: ByteArray, var p: Int = 0, val end: Int = b.size) {
            fun more() = p < end
            fun varint(): Long {
                var shift = 0; var v = 0L
                while (p < end) {
                    val x = b[p++].toInt() and 0xff
                    v = v or ((x and 0x7f).toLong() shl shift)
                    if (x < 0x80) return v
                    shift += 7
                }
                return v
            }
            /** (field, wire type, value or sub-reader) */
            fun next(): Triple<Int, Int, Any> {
                val key = varint().toInt()
                val field = key ushr 3; val wire = key and 7
                return when (wire) {
                    0 -> Triple(field, wire, varint())
                    1 -> { val v = (0 until 8).fold(0L) { acc, i -> acc or ((b[p + i].toLong() and 0xff) shl (8 * i)) }; p += 8; Triple(field, wire, v) }
                    2 -> { val len = varint().toInt(); val r = Reader(b, p, p + len); p += len; Triple(field, wire, r) }
                    5 -> { val v = (0 until 4).fold(0L) { acc, i -> acc or ((b[p + i].toLong() and 0xff) shl (8 * i)) }; p += 4; Triple(field, wire, v) }
                    else -> { p = end; Triple(field, wire, 0L) }
                }
            }
            fun string() = String(b, p, end - p, Charsets.UTF_8)
        }

        private fun frame(r: Reader, i: Int): String {
            var relPc = 0L; var fn = ""; var off = 0L; var file = ""; var build = ""
            while (r.more()) {
                val (f, _, v) = r.next()
                when (f) {
                    1 -> relPc = v as Long
                    4 -> fn = (v as Reader).string()
                    5 -> off = v as Long
                    6 -> file = (v as Reader).string()
                    8 -> build = (v as Reader).string()
                }
            }
            val func = if (fn.isNotEmpty()) " ($fn+$off)" else ""
            return "  #%02d pc %08x  %s%s%s".format(i, relPc, file, func, if (build.isNotEmpty()) " BuildId: $build" else "")
        }

        private fun thread(r: Reader): Pair<Long, String> {
            var id = 0L; var name = ""; val frames = mutableListOf<String>()
            while (r.more()) {
                val (f, _, v) = r.next()
                when (f) {
                    1 -> id = v as Long
                    2 -> name = (v as Reader).string()
                    4 -> frames += frame(v as Reader, frames.size)
                }
            }
            return id to "thread $id '$name'\n" + frames.take(48).joinToString("\n")
        }

        fun describe(bytes: ByteArray): String = runCatching {
            val r = Reader(bytes)
            var tid = 0L; var abort = ""; var signal = ""; val causes = mutableListOf<String>()
            val threads = mutableMapOf<Long, String>()
            while (r.more()) {
                val (f, _, v) = r.next()
                when (f) {
                    6 -> tid = v as Long
                    10 -> {
                        val s = v as Reader; var num = 0L; var name = ""; var code = ""; var addr = 0L
                        while (s.more()) {
                            val (sf, _, sv) = s.next()
                            when (sf) {
                                1 -> num = sv as Long
                                2 -> name = (sv as Reader).string()
                                4 -> code = (sv as Reader).string()
                                9 -> addr = sv as Long
                            }
                        }
                        signal = "signal $num ($name), code $code, fault addr 0x%x".format(addr)
                    }
                    14 -> abort = (v as Reader).string()
                    15 -> {
                        val c = v as Reader
                        while (c.more()) { val (cf, _, cv) = c.next(); if (cf == 1) causes += (cv as Reader).string() }
                    }
                    16 -> {
                        // map<uint32, Thread>: an entry with key 1 and value 2
                        val e = v as Reader
                        while (e.more()) {
                            val (ef, _, ev) = e.next()
                            if (ef == 2) { val (id, text) = thread(ev as Reader); threads[id] = text }
                        }
                    }
                }
            }
            buildString {
                appendLine(signal)
                if (abort.isNotEmpty()) appendLine("Abort message: $abort")
                causes.forEach { appendLine("Cause: $it") }
                appendLine("Crashing thread:")
                appendLine(threads[tid] ?: "(not found)")
                threads.filterKeys { it != tid }.values.take(12).forEach { appendLine(); appendLine(it) }
            }
        }.getOrElse { "(could not read the tombstone: $it)" }
    }
}

/** Shows [BrawlCrashReport.pending]: Share, Copy, or start the app anyway. Plain views only. */
class BrawlCrashActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val report = BrawlCrashReport.pending ?: run { finish(); return }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad * 2, pad, pad) }
        root.addView(TextView(this).apply {
            text = "Brawl Online crashed last time"
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "Send this report so the crash can be fixed. Dolphin has not started yet."
            textSize = 15f
            setPadding(0, pad / 2, 0, pad / 2)
        })
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(Button(this).apply {
            text = "Share report"
            setOnClickListener {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "Brawl Online crash report")
                    putExtra(Intent.EXTRA_TEXT, report)
                }, "Share crash report"))
            }
        })
        buttons.addView(Button(this).apply {
            text = "Copy"
            setOnClickListener {
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("Brawl Online crash report", report))
                Toast.makeText(this@BrawlCrashActivity, "Copied", Toast.LENGTH_SHORT).show()
            }
        })
        buttons.addView(Button(this).apply {
            text = "Start anyway"
            setOnClickListener { BrawlCrashReport.continueAnyway(this@BrawlCrashActivity) }
        })
        root.addView(buttons)
        root.addView(ScrollView(this).apply {
            addView(TextView(this@BrawlCrashActivity).apply {
                text = report
                typeface = Typeface.MONOSPACE
                textSize = 11f
                setTextIsSelectable(true)
            })
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }
}
