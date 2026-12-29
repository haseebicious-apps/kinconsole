package io.github.haseebicious.kinconsole.agent.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import androidx.annotation.Keep
import io.github.haseebicious.kinconsole.agent.IScreenCaptureService
import io.github.haseebicious.kinconsole.protocol.DisplayScaleMath
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Shizuku UserService running in uid 2000 (shell) for silent, zero-prompt screen mirroring
 * on Android 11–16 (HyperOS / AOSP) using DisplayManagerGlobal / VirtualDisplayConfig APIs.
 *
 * CRITICAL Android 15-16 constraints enforced here:
 *  - NEVER calls removed SurfaceControl.createDisplay().
 *  - NEVER passes VIRTUAL_DISPLAY_FLAG_TRUSTED (throws SecurityException for uid 2000).
 *  - Passes packageName = "com.android.shell" via DisplayManagerGlobal/IDisplayManager so
 *    AppOpsManager uid-2000 package verification succeeds cleanly on HyperOS & Android 15-16.
 */
@Keep
class ScreenCaptureUserService : IScreenCaptureService.Stub {

    private var appContext: Context? = null
    private val workerThread = HandlerThread("kc-capture-service").apply { start() }
    private val workerHandler = Handler(workerThread.looper)

    @Volatile private var activeVirtualDisplay: VirtualDisplay? = null
    @Volatile private var mirrorSurface: Surface? = null
    @Volatile private var targetShortEdge: Int = 720
    @Volatile private var targetDpi: Int = 240
    @Volatile private var lastRotation: Int = -1
    private var displayListener: DisplayManager.DisplayListener? = null

    @Keep
    constructor() {
        initHiddenApiBypass()
    }

    @Keep
    constructor(context: Context) {
        appContext = context
        initHiddenApiBypass()
    }

    private fun initHiddenApiBypass() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { HiddenApiBypass.setHiddenApiExemptions("") }
                .onFailure { Log.w(TAG, "HiddenApiBypass init warning: ${it.message}") }
        }
    }

    private fun resolveDisplayManager(): DisplayManager? {
        appContext?.getSystemService(Context.DISPLAY_SERVICE)?.let { return it as DisplayManager }
        return runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val currentAt = atClass.getMethod("currentActivityThread").invoke(null)
            val sysCtx = atClass.getMethod("getSystemContext").invoke(currentAt) as Context
            appContext = sysCtx
            sysCtx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        }.getOrNull()
    }

    override fun startMirror(surface: Surface?, maxWidth: Int, maxHeight: Int, dpi: Int) {
        if (surface == null || !surface.isValid) {
            throw IllegalArgumentException("Valid Surface required for screen mirroring")
        }
        stopMirror()
        mirrorSurface = surface
        targetShortEdge = minOf(maxWidth, maxHeight).coerceIn(360, 1080)
        targetDpi = dpi.coerceIn(120, 480)

        val dm = resolveDisplayManager()
            ?: throw IllegalStateException("DisplayManager unavailable in shell UserService")

        val exactW = (maxWidth.coerceIn(320, 1920) / 16) * 16
        val exactH = (maxHeight.coerceIn(320, 1920) / 16) * 16
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
        lastRotation = display?.rotation ?: 0

        activeVirtualDisplay = createMirrorVirtualDisplay(
            dm = dm,
            name = "kinconsole-mirror",
            width = exactW,
            height = exactH,
            dpi = targetDpi,
            surface = surface,
        )
        registerRotationWatcher(dm)
    }

    private fun registerRotationWatcher(dm: DisplayManager) {
        displayListener?.let { dm.unregisterDisplayListener(it) }
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY) return
                val surf = mirrorSurface ?: return
                if (!surf.isValid) return
                val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return
                val rot = display.rotation
                if (rot != lastRotation) {
                    lastRotation = rot
                    val (w, h, dpi, _) = computeScaledDisplaySize(dm, targetShortEdge)
                    runCatching {
                        activeVirtualDisplay?.resize(w, h, dpi)
                    }.onFailure {
                        Log.w(TAG, "Resize failed on rotation, recreating virtual display: ${it.message}")
                        runCatching { activeVirtualDisplay?.release() }
                        activeVirtualDisplay = createMirrorVirtualDisplay(dm, "kinconsole-mirror", w, h, dpi, surf)
                    }
                }
            }
        }
        displayListener = listener
        dm.registerDisplayListener(listener, workerHandler)
    }

    override fun stopMirror() {
        runCatching {
            displayListener?.let { resolveDisplayManager()?.unregisterDisplayListener(it) }
            displayListener = null
        }
        runCatching { activeVirtualDisplay?.release() }
        activeVirtualDisplay = null
        mirrorSurface = null
    }

    override fun captureSingleFrame(maxWidth: Int, quality: Int): ByteArray {
        val dm = resolveDisplayManager() ?: return ByteArray(0)
        val clampedShort = maxWidth.coerceIn(360, 1080)
        val (w, h, dpi, _) = computeScaledDisplaySize(dm, clampedShort)

        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        val latch = CountDownLatch(1)
        var capturedBitmap: Bitmap? = null

        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (capturedBitmap == null) {
                    val plane = image.planes[0]
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * w
                    val rawBmp = Bitmap.createBitmap(
                        w + rowPadding / pixelStride,
                        h,
                        Bitmap.Config.ARGB_8888,
                    )
                    rawBmp.copyPixelsFromBuffer(plane.buffer)
                    capturedBitmap = if (rawBmp.width != w || rawBmp.height != h) {
                        Bitmap.createBitmap(rawBmp, 0, 0, w, h).also { rawBmp.recycle() }
                    } else {
                        rawBmp
                    }
                    latch.countDown()
                }
            } finally {
                image.close()
            }
        }, workerHandler)

        var vd: VirtualDisplay? = null
        try {
            vd = createMirrorVirtualDisplay(dm, "kinconsole-snap", w, h, dpi, reader.surface)
            latch.await(2500, TimeUnit.MILLISECONDS)
        } finally {
            runCatching { vd?.release() }
            runCatching { reader.close() }
        }

        val bmp = capturedBitmap ?: return ByteArray(0)
        return try {
            compressWebpUnderLimit(bmp, quality.coerceIn(25, 95), MAX_SNAPSHOT_BYTES)
        } finally {
            bmp.recycle()
        }
    }

    override fun getForegroundPackage(): String {
        return runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("sh", "-c", "dumpsys activity activities | grep -m1 -E 'mResumedActivity|topResumedActivity'"))
            val line = proc.inputStream.bufferedReader().readText()
            proc.waitFor(1500, TimeUnit.MILLISECONDS)
            val match = Regex("([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)/").find(line)
            match?.groupValues?.getOrNull(1) ?: ""
        }.getOrDefault("")
    }

    override fun grantOverlaySelf(packageName: String?): Boolean {
        if (packageName.isNullOrBlank() || !packageName.matches(Regex("^[a-zA-Z0-9._]+$"))) return false
        return runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("appops", "set", packageName, "SYSTEM_ALERT_WINDOW", "allow"))
            proc.waitFor(3000, TimeUnit.MILLISECONDS) && proc.exitValue() == 0
        }.getOrDefault(false)
    }

    override fun injectKeyEvent(keyCode: Int): Boolean {
        if (keyCode !in 1..300) return false
        return runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("input", "keyevent", keyCode.toString()))
            proc.waitFor(3000, TimeUnit.MILLISECONDS) && proc.exitValue() == 0
        }.getOrDefault(false)
    }

    override fun destroy() {
        stopMirror()
        workerThread.quitSafely()
        System.exit(0)
    }

    /**
     * Mirrors Display.DEFAULT_DISPLAY using Android 14–16 scrcpy 3.x pattern:
     *   1. Try DisplayManagerGlobal with shell Context ("com.android.shell") + VirtualDisplayConfig.Builder
     *      (avoids AppOps uid-2000 package mismatch SecurityException on Android 15–16 / HyperOS).
     *   2. Fall back to DisplayManager.createVirtualDisplay(VirtualDisplayConfig, ...).
     *   3. Fall back to Android 11–13 DisplayManager.createVirtualDisplay(name, w, h, dpi, surface, flags).
     * Explicitly NEVER uses removed SurfaceControl.createDisplay or VIRTUAL_DISPLAY_FLAG_TRUSTED.
     */
    private fun createMirrorVirtualDisplay(
        dm: DisplayManager,
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
    ): VirtualDisplay {
        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION

        if (Build.VERSION.SDK_INT >= 34) {
            val config = buildVirtualDisplayConfig(name, width, height, dpi, surface, flags)
            if (config != null) {
                // Path 1: DisplayManagerGlobal with com.android.shell package attribution (scrcpy 3.x pattern)
                createViaShellContext(config)?.let { return it }

                // Path 2: DisplayManager.createVirtualDisplay(VirtualDisplayConfig, Handler, Callback)
                val viaDm = runCatching {
                    val configClass = Class.forName("android.hardware.display.VirtualDisplayConfig")
                    val createMethod = DisplayManager::class.java.getMethod(
                        "createVirtualDisplay",
                        configClass,
                        Handler::class.java,
                        VirtualDisplay.Callback::class.java,
                    )
                    createMethod.invoke(dm, config, workerHandler, null) as VirtualDisplay
                }.onFailure {
                    Log.w(TAG, "DisplayManager(VirtualDisplayConfig) fallback error: ${it.message}")
                }.getOrNull()
                if (viaDm != null) return viaDm
            }
        }

        // Path 3: Android 11–13 standard DisplayManager API
        return dm.createVirtualDisplay(name, width, height, dpi, surface, flags)
            ?: throw IllegalStateException("DisplayManager.createVirtualDisplay returned null")
    }

    private fun buildVirtualDisplayConfig(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        flags: Int,
    ): Any? = runCatching {
        val builderClass = Class.forName("android.hardware.display.VirtualDisplayConfig\$Builder")
        val ctor = builderClass.getConstructor(
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        val builder = ctor.newInstance(name, width, height, dpi)
        builderClass.getMethod("setSurface", Surface::class.java).invoke(builder, surface)
        builderClass.getMethod("setFlags", Int::class.javaPrimitiveType).invoke(builder, flags)
        runCatching {
            builderClass.getMethod("setDisplayIdToMirror", Int::class.javaPrimitiveType)
                .invoke(builder, Display.DEFAULT_DISPLAY)
        }
        builderClass.getMethod("build").invoke(builder)
    }.getOrNull()

    private fun createViaShellContext(virtualDisplayConfig: Any): VirtualDisplay? = runCatching {
        val baseCtx = appContext ?: return@runCatching null
        val shellCtx = runCatching {
            baseCtx.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY)
        }.getOrElse { baseCtx }
        val shellDm = shellCtx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val configClass = Class.forName("android.hardware.display.VirtualDisplayConfig")
        val createMethod = DisplayManager::class.java.getMethod(
            "createVirtualDisplay",
            configClass,
            Handler::class.java,
            VirtualDisplay.Callback::class.java,
        )
        createMethod.invoke(shellDm, virtualDisplayConfig, workerHandler, null) as VirtualDisplay
    }.onFailure {
        Log.w(TAG, "Shell-context VirtualDisplayConfig path fell back: ${it.message}")
    }.getOrNull()

    private data class DisplayGeom(val width: Int, val height: Int, val dpi: Int, val rotation: Int)

    private fun computeScaledDisplaySize(dm: DisplayManager, maxShortEdge: Int): DisplayGeom {
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display?.getRealMetrics(metrics)
        val rawW = if (metrics.widthPixels > 0) metrics.widthPixels else 1280
        val rawH = if (metrics.heightPixels > 0) metrics.heightPixels else 720
        val dpi = if (metrics.densityDpi > 0) metrics.densityDpi else targetDpi

        val aligned = DisplayScaleMath.computeAlignedSize(rawW, rawH, maxShortEdge)
        return DisplayGeom(aligned.width, aligned.height, dpi, display?.rotation ?: 0)
    }

    private fun compressWebpUnderLimit(bmp: Bitmap, initialQuality: Int, maxBytes: Int): ByteArray {
        var q = initialQuality
        val out = ByteArrayOutputStream()
        while (q >= 20) {
            out.reset()
            bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, q, out)
            if (out.size() <= maxBytes) return out.toByteArray()
            q -= 15
        }
        return out.toByteArray()
    }

    companion object {
        private const val TAG = "KinConsoleCaptureSvc"
        private const val MAX_SNAPSHOT_BYTES = 150 * 1024
    }
}
