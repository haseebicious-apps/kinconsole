package io.github.haseebicious.kinconsole.agent.policy

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.haseebicious.kinconsole.agent.service.AgentTransportService
import io.github.haseebicious.kinconsole.protocol.TamperAlertPayload
import java.util.concurrent.TimeUnit

/**
 * Modular device policy abstraction:
 *  - Track A (current): Standard DeviceAdminReceiver compatible with Google Family Link.
 *  - Track B (future): Device Owner implementation can plug in without refactoring callers.
 */
interface DevicePolicyController {
    val trackName: String
    fun isAdminActive(): Boolean
    fun lockScreenNow(): Boolean
    fun buildActivateAdminIntent(): Intent
    fun setLauncherIconHidden(hidden: Boolean)
    fun isLauncherIconHidden(): Boolean
}

class TrackAFamilyLinkPolicyController(
    private val context: Context,
) : DevicePolicyController {
    override val trackName: String = "Track A (Family Link Compatible Device Admin)"

    private val dpm: DevicePolicyManager =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    val adminComponent: ComponentName =
        ComponentName(context, KinConsoleDeviceAdminReceiver::class.java)

    private val launcherAliasComponent: ComponentName =
        ComponentName(context.packageName, "io.github.haseebicious.kinconsole.LauncherAlias")

    override fun isAdminActive(): Boolean = dpm.isAdminActive(adminComponent)

    override fun lockScreenNow(): Boolean {
        if (!isAdminActive()) return false
        return runCatching {
            dpm.lockNow()
            true
        }.getOrDefault(false)
    }

    override fun buildActivateAdminIntent(): Intent =
        Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent)
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "Prevents accidental uninstall of KinConsole Agent and enables parent remote screen lock.",
            )
        }

    override fun setLauncherIconHidden(hidden: Boolean) {
        val state = if (hidden) {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        context.packageManager.setComponentEnabledSetting(
            launcherAliasComponent,
            state,
            PackageManager.DONT_KILL_APP,
        )
    }

    override fun isLauncherIconHidden(): Boolean {
        val state = context.packageManager.getComponentEnabledSetting(launcherAliasComponent)
        return state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    }
}

/**
 * Track A Uninstall & Tamper Defense receiver (Google Family Link compatible).
 * Immediately dispatches a tamper_alert over the active WebSocket AND schedules a
 * WorkManager retry if momentarily offline.
 */
class KinConsoleDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        val payload = TamperAlertPayload(
            reason = "device_admin_disable_requested",
            detail = "Deactivation of KinConsole Device Admin was requested in Android Settings.",
            ts = System.currentTimeMillis(),
        )
        val delivered = AgentTransportService.dispatchTamperAlertImmediately(context, payload)
        if (!delivered) {
            TamperRetryWorker.enqueue(context, payload)
        }
        return "Warning: Deactivating KinConsole Device Admin immediately notifies parents. Only proceed with parent permission."
    }
}

class TamperRetryWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val reason = inputData.getString(KEY_REASON) ?: return Result.failure()
        val detail = inputData.getString(KEY_DETAIL) ?: ""
        val ts = inputData.getLong(KEY_TS, System.currentTimeMillis())
        val payload = TamperAlertPayload(reason = reason, detail = detail, ts = ts)
        val delivered = AgentTransportService.dispatchTamperAlertImmediately(applicationContext, payload)
        return if (delivered) Result.success() else Result.retry()
    }

    companion object {
        private const val KEY_REASON = "reason"
        private const val KEY_DETAIL = "detail"
        private const val KEY_TS = "ts"

        fun enqueue(context: Context, payload: TamperAlertPayload) {
            val data = Data.Builder()
                .putString(KEY_REASON, payload.reason)
                .putString(KEY_DETAIL, payload.detail)
                .putLong(KEY_TS, payload.ts)
                .build()
            val req = OneTimeWorkRequestBuilder<TamperRetryWorker>()
                .setInputData(data)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueue(req)
        }
    }
}
