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
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Shizuku UserService running in uid 2000 (shell) for silent, zero-prompt screen mirroring
 * on Android 11–16 (HyperOS / AOSP) using DisplayManager / VirtualDisplayConfig APIs.
 *
 * CRITICAL Android 15-16 constraints enforced here:
 *  - NEVER calls removed SurfaceControl.createDisplay().
 *  - NEVER passes VIRTUAL_DISPLAY_FLAG_TRUSTED (throws SecurityException for uid 2000).
 *  - Mirrors Display.DEFAULT_DISPLAY using standard auto-mirroring / public presentation flags.
 */
@Keep
class ScreenCaptureUserService : IScreenCaptureService.Stub {

    private var appContext: Context? = null
    private val workerThread = HandlerThread("kc-capture-service").apply { start() }
    private val workerHandler = Handler(workerThread.looper)

    @Volatile private var activeVirtualDisplay: VirtualDisplay? = null
    @Volatile private var mirrorSurface: Surface? = null
    @Volatile private var targetMaxW: Int = 1280
    @Volatile private var targetMaxH: Int = 720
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
        targetMaxW = maxWidth.coerceIn(320, 1920)
        targetMaxH = maxHeight.coerceIn(320, 1920)
        targetDpi = dpi.coerceIn(120, 480)

        val dm = resolveDisplayManager()
            ?: throw IllegalStateException("DisplayManager unavailable in shell UserService")

        val (w, h, displayDpi, rotation) = computeScaledDisplaySize(dm, targetMaxW, targetMaxH)
        lastRotation = rotation
        activeVirtualDisplay = createMirrorVirtualDisplay(
            dm = dm,
            name = "kinconsole-mirror",
            width = w,
            height = h,
            dpi = displayDpi,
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
                    val (w, h, dpi, _) = computeScaledDisplaySize(dm, targetMaxW, targetMaxH)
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
        val clampedW = maxWidth.coerceIn(320, 1280)
        val (w, h, dpi, _) = computeScaledDisplaySize(dm, clampedW, clampedW)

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
     * Mirrors Display.DEFAULT_DISPLAY using Android 14–16 DisplayManager / VirtualDisplayConfig.Builder
     * (following modern scrcpy 3.x pattern without removed SurfaceControl.createDisplay or forbidden TRUSTED flag).
     */
    private fun createMirrorVirtualDisplay(
        dm: DisplayManager,
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
    ): VirtualDisplay {
        // Safe flags under uid 2000 (explicitly NO VIRTUAL_DISPLAY_FLAG_TRUSTED)
        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION

        // Android 14+ (API 34+) VirtualDisplayConfig.Builder with setDisplayIdToMirror(0)
        if (Build.VERSION.SDK_INT >= 34) {
            val viaConfig = runCatching {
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
                val config = builderClass.getMethod("build").invoke(builder)
                val configClass = Class.forName("android.hardware.display.VirtualDisplayConfig")
                val createMethod = DisplayManager::class.java.getMethod(
                    "createVirtualDisplay",
                    configClass,
                    Handler::class.java,
                    VirtualDisplay.Callback::class.java,
                )
                createMethod.invoke(dm, config, workerHandler, null) as VirtualDisplay
            }.getOrNull()
            if (viaConfig != null) return viaConfig
        }

        // Fallback for Android 11–13 (API 30–33) standard DisplayManager.createVirtualDisplay
        return dm.createVirtualDisplay(name, width, height, dpi, surface, flags)
            ?: throw IllegalStateException("DisplayManager.createVirtualDisplay returned null")
    }

    private data class DisplayGeom(val width: Int, val height: Int, val dpi: Int, val rotation: Int)

    private fun computeScaledDisplaySize(dm: DisplayManager, maxW: Int, maxH: Int): DisplayGeom {
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display?.getRealMetrics(metrics)
        val rawW = if (metrics.widthPixels > 0) metrics.widthPixels else 1280
        val rawH = if (metrics.heightPixels > 0) metrics.heightPixels else 720
        val dpi = if (metrics.densityDpi > 0) metrics.densityDpi else targetDpi

        val scale = min(1f, min(maxW.toFloat() / rawW.toFloat(), maxH.toFloat() / rawH.toFloat()))
        // Align to multiples of 16 for hardware H.265/H.264 MediaCodec compatibility
        val scaledW = ((rawW * scale).roundToInt() / 16).coerceAtLeast(20) * 16
        val scaledH = ((rawH * scale).roundToInt() / 16).coerceAtLeast(20) * 16
        return DisplayGeom(scaledW, scaledH, dpi, display?.rotation ?: 0)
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
