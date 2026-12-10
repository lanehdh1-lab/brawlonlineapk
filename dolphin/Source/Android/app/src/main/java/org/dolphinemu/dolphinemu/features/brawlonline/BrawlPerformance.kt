// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Build
import android.os.PowerManager
import org.dolphinemu.dolphinemu.features.settings.model.NativeConfig
import org.dolphinemu.dolphinemu.features.settings.model.Settings
import org.dolphinemu.dolphinemu.utils.Log

/**
 * Online play on a phone: with rollback, a phone that misses frames or a Wi-Fi radio that naps
 * between packets shows up as lag on both players' screens.
 *  - While a game is on screen: Android's low-latency Wi-Fi (no power-save naps between packets)
 *    and, where the phone has it, sustained performance mode (a steady CPU speed instead of
 *    bursts and drops when the phone warms up).
 *  - "Use phone graphics settings" (Game setup): the graphics settings that suit this phone's GPU.
 */
object BrawlPerformance {
    private var wifiLock: WifiManager.WifiLock? = null

    /** EmulationActivity.onResume. */
    fun onGameResumed(activity: Activity) {
        runCatching {
            if (wifiLock == null) {
                val wifi = activity.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                else WifiManager.WIFI_MODE_FULL_HIGH_PERF
                wifiLock = wifi.createWifiLock(mode, "BrawlOnline:game").apply { setReferenceCounted(false) }
            }
            wifiLock?.acquire()
        }.onFailure { Log.warning("[BrawlPerformance] Wi-Fi lock: $it") }
        runCatching {
            val pm = activity.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isSustainedPerformanceModeSupported) activity.window.setSustainedPerformanceMode(true)
        }
    }

    /** EmulationActivity.onPause. */
    fun onGamePaused(activity: Activity) {
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        runCatching { activity.window.setSustainedPerformanceMode(false) }
    }

    data class PhoneGraphics(val gpu: String, val backend: String, val why: String) {
        val backendLabel get() = if (backend == "Vulkan") "Vulkan" else "OpenGL"
    }

    /** The GPU's name as its OpenGL ES driver reports it ("Adreno (TM) 660"), or "" if unknown. */
    fun gpuName(): String {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return ""
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return ""
        try {
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            val attribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE,
            )
            if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0) || count[0] == 0) return ""
            val context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            val surface = EGL14.eglCreatePbufferSurface(display, configs[0],
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            try {
                if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return ""
                return GLES20.glGetString(GLES20.GL_RENDERER) ?: ""
            } finally {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(display, surface)
                EGL14.eglDestroyContext(display, context)
            }
        } finally {
            EGL14.eglTerminate(display)
        }
    }

    /**
     * Vulkan where this phone's GPU and driver run Dolphin well, else OpenGL: Adreno 600 and newer
     * (Snapdragon 845 on), Mali Valhall and newer (G57/G68/G77/G78, G310 on, Immortalis) and
     * Samsung Xclipse take Vulkan; older Adreno and Mali, PowerVR and anything unknown or without
     * Vulkan 1.1 take OpenGL, whose drivers there are the steadier.
     */
    fun recommend(context: Context): PhoneGraphics {
        val gpu = runCatching { gpuName() }.getOrDefault("").trim()
        val vulkan11 = Build.VERSION.SDK_INT >= 24 &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, 0x401000)
        val name = gpu.ifEmpty { "this phone's GPU" }
        if (!vulkan11) return PhoneGraphics(name, "OGL", "no Vulkan 1.1 driver on this phone")
        val lower = gpu.lowercase()
        val number = Regex("(\\d{2,4})").find(lower.substringAfter("adreno").substringAfter("mali"))?.value?.toIntOrNull()
        return when {
            "adreno" in lower && number != null && number >= 600 ->
                PhoneGraphics(name, "Vulkan", "Adreno 600 and newer run Dolphin best on Vulkan")
            "adreno" in lower -> PhoneGraphics(name, "OGL", "older Adreno GPUs are steadier on OpenGL")
            "immortalis" in lower || "xclipse" in lower ->
                PhoneGraphics(name, "Vulkan", "this GPU runs Dolphin best on Vulkan")
            "mali-g" in lower && number != null && (number in setOf(57, 68, 77, 78) || number >= 310) ->
                PhoneGraphics(name, "Vulkan", "newer Mali GPUs run Dolphin best on Vulkan")
            "mali" in lower -> PhoneGraphics(name, "OGL", "older Mali GPUs are steadier on OpenGL")  // Mali-T, G31-G76
            else -> PhoneGraphics(name, "OGL", "OpenGL is the safer choice for this GPU")
        }
    }

    /**
     * Writes the phone graphics settings: the chosen backend, the game's own resolution, no
     * anti-aliasing or post-processing, shaders compiled in the background (objects appear a
     * moment later the first time instead of the game hitching) and the shader cache loaded before
     * the game starts, graphics work on its own thread. All of it can be changed again in
     * Settings > Graphics.
     */
    fun apply(choice: PhoneGraphics) {
        val layer = NativeConfig.LAYER_BASE
        NativeConfig.setString(layer, Settings.FILE_DOLPHIN, Settings.SECTION_INI_CORE, "GFXBackend", choice.backend)
        val gfx = Settings.FILE_GFX
        NativeConfig.setInt(layer, gfx, Settings.SECTION_GFX_SETTINGS, "InternalResolution", 1)
        NativeConfig.setInt(layer, gfx, Settings.SECTION_GFX_SETTINGS, "MSAA", 1)
        NativeConfig.setBoolean(layer, gfx, Settings.SECTION_GFX_SETTINGS, "SSAA", false)
        NativeConfig.setInt(layer, gfx, Settings.SECTION_GFX_SETTINGS, "ShaderCompilationMode", 3)
        NativeConfig.setBoolean(layer, gfx, Settings.SECTION_GFX_SETTINGS, "WaitForShadersBeforeStarting", true)
        NativeConfig.setBoolean(layer, gfx, Settings.SECTION_GFX_SETTINGS, "BackendMultithreading", true)
        NativeConfig.setBoolean(layer, gfx, Settings.SECTION_GFX_SETTINGS, "FastDepthCalc", true)
        NativeConfig.setString(layer, gfx, Settings.SECTION_GFX_ENHANCEMENTS, "PostProcessingShader", "")
        NativeConfig.setBoolean(layer, gfx, Settings.SECTION_GFX_ENHANCEMENTS, "ArbitraryMipmapDetection", false)
        NativeConfig.save(layer)
    }
}
