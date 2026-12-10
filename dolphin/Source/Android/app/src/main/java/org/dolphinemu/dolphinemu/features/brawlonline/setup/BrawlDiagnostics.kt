// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline.setup

import org.dolphinemu.dolphinemu.utils.FileBrowserHelper
import android.content.Context
import android.os.Build
import android.os.StatFs
import org.dolphinemu.dolphinemu.BuildConfig
import org.dolphinemu.dolphinemu.NativeLibrary
import org.dolphinemu.dolphinemu.features.settings.model.BooleanSetting
import org.dolphinemu.dolphinemu.features.settings.model.IntSetting
import org.dolphinemu.dolphinemu.features.settings.model.NativeConfig
import org.dolphinemu.dolphinemu.features.settings.model.StringSetting
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
import java.io.File
import java.io.RandomAccessFile
import java.time.Instant

/**
 * A log of what the emulator does and a report of the setup, for a game that does not start (the
 * desktop launcher does the same: Logs/dolphin.log at info level, netplay_args.ts LOGGING_CONFIG_ARGS).
 */
object BrawlDiagnostics {
    private const val LOG_TAIL_BYTES = 400 * 1024L

    // Dolphin's log types (Common/Logging/LogManager.cpp); a name it does not know is ignored.
    private val LOG_TYPES = listOf(
        "MASTER", "BOOT", "CORE", "OSREPORT", "OSREPORT_HLE", "DVD", "DISCIO", "IOS",
        "IOS_ES", "HLE", "VIDEO", "NETPLAY", "Brawlback",
    )

    // Per-read disc, SD card and NAND lines: thousands a minute, they pushed a whole online match
    // out of Android's log before the report could read it. The disc check covers the disc now.
    private val QUIET_LOG_TYPES = listOf("IOS_DI", "IOS_FS", "IOS_SD")

    /** Writes Logs/dolphin.log at info level for the next game run (takes effect at once). */
    fun enableLogging() {
        val layer = NativeConfig.LAYER_BASE
        val file = "Logger"
        NativeConfig.setBoolean(layer, file, "Options", "WriteToFile", true)
        NativeConfig.setInt(layer, file, "Options", "Verbosity", 4)
        for (type in LOG_TYPES)
            NativeConfig.setBoolean(layer, file, "Logs", type, true)
        for (type in QUIET_LOG_TYPES)
            NativeConfig.setBoolean(layer, file, "Logs", type, false)
        NativeConfig.save(layer)
        NativeLibrary.ReloadLoggerConfig()
    }

    private fun lastLaunchFile() = File(File(DirectoryInitialization.getUserDirectory(), "Online"), "last-launch.txt")

    /** What the Brawl Online screen booted last, for the report. */
    fun noteLaunch(bootFile: String, disc: String) {
        val f = lastLaunchFile()
        f.parentFile?.mkdirs()
        f.writeText("${Instant.now()} boot=$bootFile disc=$disc")
    }

    private fun exitFile() = File(File(DirectoryInitialization.getUserDirectory(), "Online"), "last-exit-cpu.txt")

    /** Where the game's CPU was when the player left the game (a frozen game: the loop it is in). */
    fun noteExit() {
        runCatching {
            val snap = BrawlSetupNative.cpuSnapshot()
            if (snap.isEmpty()) return
            val f = exitFile()
            f.parentFile?.mkdirs()
            val status = runCatching { File(f.parentFile, "game-status.json").readText() }.getOrDefault("")
            f.writeText("${Instant.now()}\n$snap" + (if (status.isNotEmpty()) "game-status.json: $status\n" else ""))
        }
    }

    private fun logFile() = File(File(DirectoryInitialization.getUserDirectory(), "Logs"), "dolphin.log")

    /** The report: the device, the setup on disk, and the end of the emulator's log. */
    fun report(context: Context, installer: BrawlSetupInstaller): String {
        val user = File(DirectoryInitialization.getUserDirectory())
        val out = StringBuilder()
        fun line(text: String) { out.append(text).append('\n') }

        line("Brawl Online diagnostic report, ${Instant.now()}")
        line("${org.dolphinemu.dolphinemu.features.brawlonline.BrawlVersion.label()} (${BuildConfig.VERSION_NAME}, versionCode ${BuildConfig.VERSION_CODE})")
        line("App ${BuildConfig.VERSION_NAME}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), " +
            "${Build.MANUFACTURER} ${Build.MODEL}, ABIs ${Build.SUPPORTED_ABIS.joinToString()}")
        line("Free space: ${runCatching { StatFs(user.path).availableBytes / (1024 * 1024) }.getOrNull()} MB")
        line("")

        line("== Setup ==")
        val status = runCatching { installer.status() }
        status.onSuccess { line(it.toString()) }.onFailure { line("status failed: $it") }
        line("sd.raw: ${installer.sdCard.let { "${it.exists()}, ${it.length()} bytes" }}")
        File(user, "Launcher").listFiles()?.sorted()?.forEach { line("Launcher/${it.name}: ${it.length()} bytes") }
        line("NetplaySave files: ${File(user, "NetplaySave").walkTopDown().count { it.isFile }}")
        line("Brawl NAND save files: ${File(user, "Wii/title/00010000/52534245/data").walkTopDown().count { it.isFile }}")
        runCatching {
            val card = installer.sdCard
            line("sd.raw modified: ${Instant.ofEpochMilli(card.lastModified())}")
        }
        File(user, "Wii/title/00010000/52534245/data").listFiles()?.sorted()
            ?.forEach { line("  NAND save ${it.name}: ${it.length()} bytes") }
        File(user, "Wii/title/00000001").listFiles()?.sorted()?.forEach { title ->
            val content = File(title, "content").listFiles()?.map { it.name }?.sorted().orEmpty()
            line("  Wii system title ${title.name}: content ${content.size} files ${content.take(6)}")
        }
        File(user, "SaveBackups/RSBE").listFiles()?.sorted()?.forEach { line("  save backup: ${it.name}") }
        line("Brawl disc check (unmodified NTSC-U Brawl, as the desktop launcher requires):")
        runCatching {
            val disc = StringSetting.MAIN_DEFAULT_ISO.string
            if (disc.isEmpty()) line("  no disc chosen")
            else {
                val check = BrawlSetupNative.discCheck(disc)
                check.lines().filter { it.isNotBlank() }.forEach { line("  $it") }
                val gd = Regex("(?m)^game_data: ([0-9a-f]{40})$").find(check)?.groupValues?.get(1)
                val damaged = BrawlSetupInstaller.damagedFrom(check)
                line("  data: " + if (damaged == null) "every checked block passes the disc's hashes"
                    else "DAMAGED from raw offset 0x%x (%.2f GB): the image file is bad there".format(damaged, damaged / 1e9))
                compareReads(context, disc, check).forEach { line("  $it") }
                line("  verdict: " + when {
                    gd == null -> "could not tell"
                    gd in BrawlSetupInstaller.RETAIL_GAME_DATA -> "unmodified Brawl"
                    else -> "MODIFIED image (not Rev 1 or Rev 2 retail)"
                })
            }
        }.onFailure { line("  could not check: $it") }
        line("Last exit from a game (where its CPU was):")
        runCatching { exitFile().readLines().forEach { line("  $it") } }.onFailure { line("  none recorded") }
        runCatching { line("Last launch: " + lastLaunchFile().readText()) }
            .onFailure { line("Last launch: none from the Brawl Online screen") }
        runCatching {
            val prefs = context.getSharedPreferences("brawlonline", Context.MODE_PRIVATE)
            line("Brawl Online game choice: ${prefs.all["gamePath"]}")
        }
        line("Game running now: ${runCatching { NativeLibrary.IsRunning() }.getOrNull()}")
        runCatching {
            val gs = java.io.File(org.dolphinemu.dolphinemu.utils.DirectoryInitialization.getUserDirectory(),
                "GameSettings/ID-Project+ Netplay Launcher.ini")
            line("Launcher game settings (rollback needs GPUDeterminismMode): " +
                if (gs.exists()) gs.readLines().filter { "=" in it }.joinToString("; ") { it.trim() } else "MISSING")
        }
        line("Online match engine (session backend): " +
            (runCatching { BrawlSetupNative.sessionBackend() }.getOrNull()?.ifEmpty { "NONE: connected matches can't start" } ?: "unknown"))
        runCatching { line("setup.json: " + File(user, "Online/setup.json").readText().replace("\n", " ")) }
        runCatching {
            line("game-status.json: " + File(user, "Online/game-status.json").readText().replace("\n", " "))
        }
        line("")

        line("== Settings ==")
        runCatching {
            line("DefaultISO: ${StringSetting.MAIN_DEFAULT_ISO.string}")
            line("GFX backend: ${StringSetting.MAIN_GFX_BACKEND.string}")
            line("CPU core: ${IntSetting.MAIN_CPU_CORE.int}, dual core: ${BooleanSetting.MAIN_CPU_THREAD.boolean}")
            line("Wii SD card: ${BooleanSetting.MAIN_WII_SD_CARD.boolean}")
            line("Wii SD card path: ${StringSetting.MAIN_WII_SD_CARD_IMAGE_PATH.string}")
            line("SD folder sync: ${BooleanSetting.MAIN_WII_SD_CARD_ENABLE_FOLDER_SYNC.boolean}")
            line("Wii Remote 1 source: ${IntSetting.WIIMOTE_1_SOURCE.int}, GC port 1 device: ${IntSetting.MAIN_SI_DEVICE_0.int}")
            line("Touch overlay: ${BooleanSetting.MAIN_SHOW_INPUT_OVERLAY.boolean}, cheats: ${BooleanSetting.MAIN_ENABLE_CHEATS.boolean}")
            line("Path checks (Dolphin's launch warning): default ISO " +
                "${FileBrowserHelper.isPathEmptyOrValid(StringSetting.MAIN_DEFAULT_ISO)}, " +
                "FS ${FileBrowserHelper.isPathEmptyOrValid(StringSetting.MAIN_FS_PATH)}, " +
                "dump ${FileBrowserHelper.isPathEmptyOrValid(StringSetting.MAIN_DUMP_PATH)}, " +
                "load ${FileBrowserHelper.isPathEmptyOrValid(StringSetting.MAIN_LOAD_PATH)}, " +
                "resource pack ${FileBrowserHelper.isPathEmptyOrValid(StringSetting.MAIN_RESOURCEPACK_PATH)}")
        }.onFailure { line("settings failed: $it") }
        line("")

        line("== Emulator log (end of Logs/dolphin.log) ==")
        val log = logFile()
        if (!log.isFile) {
            line("(no log yet: start the game once with this version of the app open, then save the report again)")
        } else {
            runCatching {
                RandomAccessFile(log, "r").use { f ->
                    val start = maxOf(0L, f.length() - LOG_TAIL_BYTES)
                    f.seek(start)
                    val bytes = ByteArray((f.length() - start).toInt())
                    f.readFully(bytes)
                    if (start > 0)
                        line("(first ${start / 1024} KB left out)")
                    out.append(String(bytes, Charsets.UTF_8))
                }
            }.onFailure { line("could not read the log: $it") }
        }
        line("")
        line("== How this app's last runs ended (Android's record: crashes, freezes, kills) ==")
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val am = context.getSystemService(android.app.ActivityManager::class.java)
                val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, 6)
                if (exits.isEmpty()) line("(none recorded)")
                var tombstones = 0
                exits.forEach { e ->
                    line("${Instant.ofEpochMilli(e.timestamp)} pid ${e.pid} ${exitReason(e.reason)} " +
                        "status ${e.status} importance ${e.importance}: ${e.description}")
                    // A native crash comes with its tombstone: where each thread was (the newest three).
                    if (e.reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE &&
                        android.os.Build.VERSION.SDK_INT >= 31 && tombstones < 3
                    ) {
                        tombstones++
                        val bytes = runCatching { e.traceInputStream?.use { it.readBytes() } }.getOrNull()
                        if (bytes == null) line("    (Android kept no tombstone)")
                        else org.dolphinemu.dolphinemu.features.brawlonline.BrawlTombstone
                            .describe(bytes, frames = 40, otherThreads = 3)
                            .lines().forEach { line("    " + it.take(300)) }
                    }
                    // A freeze (ANR) comes with the threads' stacks as text.
                    if (e.reason == android.app.ApplicationExitInfo.REASON_ANR) {
                        runCatching {
                            e.traceInputStream?.bufferedReader()?.readLines()?.take(80)?.forEach { line("    " + it.take(200)) }
                        }
                    }
                }
            } else line("(needs Android 11)")
        }.onFailure { line("could not read: $it") }
        line("")
        // An app may read its own log: Dolphin's native messages, crashes and graphics errors land here.
        val lines = runCatching {
            ProcessBuilder("logcat", "-d", "-v", "time", "-t", "20000").redirectErrorStream(true).start()
                .inputStream.bufferedReader().readLines()
        }.getOrDefault(emptyList())
        line("== Online timeline (matchmaking, rollback session, scenes, results; from Android's log) ==")
        run {
            val online = Regex("""N\[NETPLAY]|I\[NETPLAY]|E\[NETPLAY]|W\[NETPLAY]|\[Brawlback]|\[BRAWLBACK]|gprb|OSREPORT]: (sc|sq|mu)\w+ -> |Speed check|Rooms:|Ranked:""")
            val timeline = lines.filter {
                online.containsMatchIn(it) &&
                    // The game polls these every second; the state changes are kept.
                    !it.contains("SEARCH_GAMES 0 ->") && !it.contains("ROOM poll 0 0")
            }.takeLast(300)
            if (timeline.isEmpty()) line("(nothing)") else timeline.forEach { line(it.take(300)) }
        }
        line("")
        line("== Android log of this app (warnings and errors, Dolphin and Brawl Online lines) ==")
        runCatching {
            val keep = lines.filter {
                (it.contains(" W/") || it.contains(" E/") || it.contains(" F/") ||
                    it.contains("olphin") || it.contains("rawl") || it.contains("Emulation")) &&
                    // Per-read SD card lines and window bookkeeping crowd out everything else.
                    !it.contains("I[IOS_SD]: DMA") && !it.contains("/VRI[") && !it.contains("/BLASTBufferQueue") &&
                    !it.contains("/InsetsController") && !it.contains("/InsetsSourceConsumer") &&
                    !it.contains("/SurfaceView@") && !it.contains("Access denied finding property")
            }.takeLast(400)
            val sdReads = lines.count { it.contains("I[IOS_SD]: DMA") }
            if (sdReads > 0) line("($sdReads SD card read lines left out; last: ${lines.last { it.contains("I[IOS_SD]: DMA") }.take(120)})")
            if (keep.isEmpty()) line("(nothing)") else keep.forEach { line(it.take(300)) }
        }.onFailure { line("could not read the Android log: $it") }
        return out.toString()
    }

    private fun exitReason(r: Int): String = when (r) {
        android.app.ApplicationExitInfo.REASON_CRASH -> "CRASH (Java)"
        android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH (native)"
        android.app.ApplicationExitInfo.REASON_ANR -> "FROZE (ANR)"
        android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW MEMORY"
        android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "exited"
        android.app.ApplicationExitInfo.REASON_SIGNALED -> "killed by signal"
        android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "closed by user"
        android.app.ApplicationExitInfo.REASON_OTHER -> "other"
        android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "too much CPU/resources"
        android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission change"
        android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency died"
        android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "startup failed"
        else -> "reason $r"
    }

    /**
     * Reads the same bytes of the image file through Dolphin's disc reader and through Android's
     * own file reading, at the costume files' places and where the data first fails its hashes.
     * Equal bytes with failing hashes: the file itself is damaged. Different bytes: Dolphin's reader
     * goes wrong there (the file is fine).
     */
    private fun compareReads(context: Context, path: String, check: String): List<String> {
        if (Regex("(?m)^blob_type: 0$").find(check) == null)
            return listOf("read compare: skipped (not a plain .iso)")
        val offsets = Regex("raw_off=0x([0-9a-f]+)").findAll(check).map { it.groupValues[1].toLong(16) }.toMutableList()
        BrawlSetupInstaller.damagedFrom(check)?.let { offsets += it }
        offsets += listOf(0x10000L, 0x7fff_f000L, 0x8000_0000L, 0x1_0000_0000L)
        val size = Regex("(?m)^raw_size: (\\d+)$").find(check)?.groupValues?.get(1)?.toLong() ?: Long.MAX_VALUE
        return offsets.distinct().sorted().filter { it + 64 <= size }.map { off ->
            val native = runCatching { BrawlSetupNative.rawRead(path, off, 64) }.getOrNull()
            val java = runCatching { javaRead(context, path, off, 64) }.getOrNull()
            val verdict = when {
                native == null || native.isEmpty() -> "DOLPHIN READ FAILED"
                java == null -> "android read failed"
                native.contentEquals(java) -> "same"
                else -> "DIFFERENT (dolphin ${native.take(8).hex()} android ${java.take(8).hex()})"
            }
            "read compare at 0x%x (%.2f GB): %s".format(off, off / 1e9, verdict)
        }
    }

    private fun List<Byte>.hex() = joinToString("") { "%02x".format(it) }

    private fun javaRead(context: Context, path: String, offset: Long, length: Int): ByteArray {
        val buf = java.nio.ByteBuffer.allocate(length)
        fun fill(channel: java.nio.channels.FileChannel) {
            while (buf.hasRemaining()) {
                if (channel.read(buf, offset + buf.position()) < 0) break
            }
        }
        if (path.startsWith("content://")) {
            context.contentResolver.openFileDescriptor(android.net.Uri.parse(path), "r")!!.use { pfd ->
                java.io.FileInputStream(pfd.fileDescriptor).channel.let(::fill)
            }
        } else {
            RandomAccessFile(path, "r").use { fill(it.channel) }
        }
        return buf.array().copyOf(buf.position())
    }
}
