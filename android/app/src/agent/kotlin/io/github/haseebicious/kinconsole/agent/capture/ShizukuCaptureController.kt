package io.github.haseebicious.kinconsole.agent.capture

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.view.Surface
import io.github.haseebicious.kinconsole.BuildConfig
import io.github.haseebicious.kinconsole.agent.IScreenCaptureService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

enum class ShizukuState(val wireValue: String) {
    RUNNING("running"),
    STOPPED("stopped"),
    DENIED("denied"),
}

/**
 * Manages Shizuku (kirizuku / Shizuku-Next) binder checks, permission state,
 * and on-demand binding of ScreenCaptureUserService (uid 2000).
 *
 * Non-Shizuku features (alerts, overlays, telemetry, tamper alerts, volume/TTS)
 * keep operating normally even when Shizuku is stopped after a tablet reboot.
 */
class ShizukuCaptureController(
    private val context: Context,
    private val onShizukuLost: () -> Unit = {},
) {
    private val _state = MutableStateFlow(ShizukuState.STOPPED)
    val state: StateFlow<ShizukuState> = _state

    @Volatile private var boundService: IScreenCaptureService? = null
    @Volatile private var pendingBind: CompletableDeferred<IScreenCaptureService?>? = null
    private var lastWasRunning = false

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(context.packageName, ScreenCaptureUserService::class.java.name))
            .daemon(false)
            .processNameSuffix("capture")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = if (binder != null && binder.pingBinder()) {
                IScreenCaptureService.Stub.asInterface(binder)
            } else {
                null
            }
            boundService = svc
            pendingBind?.complete(svc)
            pendingBind = null
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            boundService = null
            refreshState()
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        boundService = null
        if (lastWasRunning) {
            lastWasRunning = false
            onShizukuLost()
        }
        _state.value = ShizukuState.STOPPED
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshState()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        refreshState()
    }

    fun startMonitoring() {
        runCatching {
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        }
        refreshState()
    }

    fun stopMonitoring() {
        unbind()
        runCatching {
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        }
    }

    fun refreshState(): ShizukuState {
        val current = runCatching {
            if (!Shizuku.pingBinder()) {
                ShizukuState.STOPPED
            } else if (Shizuku.isPreV11()) {
                ShizukuState.STOPPED
            } else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                ShizukuState.RUNNING
            } else {
                ShizukuState.DENIED
            }
        }.getOrDefault(ShizukuState.STOPPED)

        if (lastWasRunning && current != ShizukuState.RUNNING) {
            onShizukuLost()
        }
        lastWasRunning = current == ShizukuState.RUNNING
        _state.value = current
        return current
    }

    fun requestPermission(requestCode: Int = 1001) {
        runCatching {
            if (Shizuku.pingBinder() && Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(requestCode)
            }
        }
    }

    suspend fun ensureBound(): Result<IScreenCaptureService> = withContext(Dispatchers.IO) {
        val st = refreshState()
        if (st != ShizukuState.RUNNING) {
            return@withContext Result.failure(
                IllegalStateException(
                    if (st == ShizukuState.DENIED) {
                        "Shizuku permission denied — grant permission in kirizuku on tablet"
                    } else {
                        "Shizuku inactive — restart kirizuku on tablet"
                    },
                ),
            )
        }

        boundService?.takeIf { it.asBinder().pingBinder() }?.let {
            return@withContext Result.success(it)
        }

        val deferred = CompletableDeferred<IScreenCaptureService?>()
        pendingBind = deferred
        runCatching {
            Shizuku.bindUserService(userServiceArgs, connection)
        }.onFailure {
            pendingBind = null
            return@withContext Result.failure(it)
        }

        val svc = withTimeoutOrNull(6_000L) { deferred.await() }
        if (svc != null) {
            Result.success(svc)
        } else {
            Result.failure(IllegalStateException("Timed out binding Shizuku capture UserService"))
        }
    }

    suspend fun startMirror(surface: Surface, maxWidth: Int, maxHeight: Int, dpi: Int): Result<Unit> {
        val svc = ensureBound().getOrElse { return Result.failure(it) }
        return runCatching { svc.startMirror(surface, maxWidth, maxHeight, dpi) }
    }

    fun stopMirror() {
        runCatching { boundService?.stopMirror() }
    }

    suspend fun captureSingleFrame(maxWidth: Int = 960, quality: Int = 75): Result<ByteArray> =
        withContext(Dispatchers.IO) {
            val svc = ensureBound().getOrElse { return@withContext Result.failure(it) }
            runCatching {
                val bytes = svc.captureSingleFrame(maxWidth, quality)
                if (bytes == null || bytes.isEmpty()) {
                    throw IllegalStateException("Capture returned empty frame")
                }
                bytes
            }
        }

    fun queryForegroundPackage(): String {
        val svc = boundService ?: return ""
        return runCatching { svc.foregroundPackage.orEmpty() }.getOrDefault("")
    }

    suspend fun grantOverlayViaShizuku(): Boolean = withContext(Dispatchers.IO) {
        val svc = ensureBound().getOrNull() ?: return@withContext false
        runCatching { svc.grantOverlaySelf(context.packageName) }.getOrDefault(false)
    }

    suspend fun injectMediaPauseKey(): Boolean = withContext(Dispatchers.IO) {
        val svc = ensureBound().getOrNull() ?: return@withContext false
        runCatching { svc.injectKeyEvent(127) }.getOrDefault(false)
    }

    fun unbind() {
        runCatching { boundService?.stopMirror() }
        runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
        boundService = null
    }
}
