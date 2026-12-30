package io.github.haseebicious.kinconsole.agent.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.haseebicious.kinconsole.agent.capture.ShizukuCaptureController
import io.github.haseebicious.kinconsole.agent.capture.ShizukuState
import io.github.haseebicious.kinconsole.agent.policy.TrackAFamilyLinkPolicyController
import io.github.haseebicious.kinconsole.agent.service.AgentTransportService
import io.github.haseebicious.kinconsole.protocol.QrPairingCodec
import io.github.haseebicious.kinconsole.shared.network.ConnectionMode
import io.github.haseebicious.kinconsole.shared.storage.IdentityRepository
import io.github.haseebicious.kinconsole.shared.storage.PairingConfig
import io.github.haseebicious.kinconsole.shared.theme.KinConsoleTheme
import kotlinx.coroutines.launch

class AgentSetupActivity : ComponentActivity() {
    private var shizukuController: ShizukuCaptureController? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val repo = IdentityRepository(this)
        val policy = TrackAFamilyLinkPolicyController(this)
        val shizuku = ShizukuCaptureController(this).also {
            it.startMonitoring()
            shizukuController = it
        }

        setContent {
            KinConsoleTheme {
                AgentSetupScreen(repo = repo, policy = policy, shizuku = shizuku)
            }
        }
    }

    override fun onDestroy() {
        shizukuController?.stopMonitoring()
        shizukuController = null
        super.onDestroy()
    }
}

@Composable
private fun AgentSetupScreen(
    repo: IdentityRepository,
    policy: TrackAFamilyLinkPolicyController,
    shizuku: ShizukuCaptureController,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    val config by repo.configFlow.collectAsState(initial = PairingConfig())
    val connMode by AgentTransportService.connectionMode.collectAsState()
    val connDetail by AgentTransportService.connectionDetail.collectAsState()
    val shizukuState by shizuku.state.collectAsState()

    var deviceId by remember { mutableStateOf("…") }
    var deviceNameInput by remember { mutableStateOf(config.deviceName) }
    var qrPasteInput by remember { mutableStateOf("") }
    var pinInput by remember { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf("") }
    var showScanner by remember { mutableStateOf(false) }
    var refreshTick by remember { mutableIntStateOf(0) }

    val notifPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        refreshTick++
    }

    // Auto-refresh every status indicator when returning from Android Settings
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                shizuku.refreshState()
                refreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        deviceId = repo.getOrCreateIdentity().deviceId
    }
    LaunchedEffect(config.isConfigured) {
        if (config.isConfigured && connMode == ConnectionMode.DISCONNECTED) {
            runCatching { AgentTransportService.start(context) }
        }
    }
    LaunchedEffect(config.deviceName) {
        if (deviceNameInput.isBlank()) deviceNameInput = config.deviceName
    }

    val pm = context.getSystemService(PowerManager::class.java)
    val batteryExempt = remember(refreshTick) { pm.isIgnoringBatteryOptimizations(context.packageName) }
    val overlayGranted = remember(refreshTick) { Settings.canDrawOverlays(context) }
    val adminActive = remember(refreshTick) { policy.isAdminActive() }
    val iconHidden = remember(refreshTick, config.launcherHidden) { policy.isLauncherIconHidden() }
    val notificationsGranted = remember(refreshTick) {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    fun applyPairingString(raw: String) {
        runCatching { QrPairingCodec.decode(raw) }
            .onSuccess { parsed ->
                scope.launch {
                    runCatching {
                        repo.applyQrPairing(parsed, deviceNameInput.ifBlank { null })
                        AgentTransportService.start(context, reconnect = true)
                    }.onSuccess {
                        val target = if (parsed.brokerWss.isNotBlank() && !parsed.brokerWss.contains("example.com")) {
                            parsed.brokerWss
                        } else {
                            parsed.localHost?.let { "Local Direct ($it:${parsed.hotspotPort})" } ?: "Hotspot Direct"
                        }
                        statusMessage = "Paired with ${parsed.householdId} → $target"
                        refreshTick++
                    }.onFailure { err ->
                        statusMessage = "Pairing save/start failed: ${err.message}"
                    }
                }
            }
            .onFailure { statusMessage = "Invalid QR: ${it.message}" }
    }

    if (showScanner) {
        QrScannerDialog(
            onScanned = { raw ->
                showScanner = false
                applyPairingString(raw)
            },
            onDismiss = { showScanner = false },
        )
    }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("KinConsole Agent Setup", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(
                "Device ID: $deviceId",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // Live Transport Diagnostics Banner
            val linkColor = when (connMode) {
                ConnectionMode.CLOUD, ConnectionMode.HOTSPOT_DIRECT -> Color(0xFF22C55E)
                ConnectionMode.DISCONNECTED -> Color(0xFFF59E0B)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(linkColor.copy(alpha = 0.14f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Connection: ${connMode.name}", color = linkColor, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelMedium)
                    Text(connDetail, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(onClick = {
                    runCatching { AgentTransportService.start(context, reconnect = true) }
                    refreshTick++
                }) { Text("Reconnect") }
            }

            if (statusMessage.isNotBlank()) {
                Text(statusMessage, color = Color(0xFF22C55E), style = MaterialTheme.typography.bodySmall)
            }

            // 1. Pairing Section
            ChecklistCard(
                title = "1. Pair with Parent Console",
                ok = config.isConfigured,
                subtitle = if (config.isConfigured) {
                    val dest = if (config.hasRealCloudBroker) config.brokerWss else "Direct (${config.localDirectHost.ifBlank { "Hotspot" }}:${config.hotspotPort})"
                    "Household: ${config.householdId} · Target: $dest"
                } else {
                    "Scan Parent QR code (KC1:) or paste pairing payload below"
                },
            ) {
                OutlinedTextField(
                    value = deviceNameInput,
                    onValueChange = { deviceNameInput = it },
                    label = { Text("Tablet Name (e.g., Kids Pad 1)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { showScanner = true }) { Text("Scan QR Code") }
                    OutlinedButton(onClick = {
                        val pasted = clipboard.getText()?.text.orEmpty().trim()
                        if (pasted.isNotBlank()) {
                            qrPasteInput = pasted
                            applyPairingString(pasted)
                        } else {
                            statusMessage = "Clipboard is empty"
                        }
                    }) { Text("Paste & Pair") }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = qrPasteInput,
                    onValueChange = { qrPasteInput = it },
                    label = { Text("Or Paste KC1:... Pairing Code") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = {
                        applyPairingString(qrPasteInput)
                        qrPasteInput = ""
                    },
                ) { Text("Import Pairing Code") }
            }

            // 2. Notifications Permission (Android 13+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ChecklistCard(
                    title = "2. Notifications Permission",
                    ok = notificationsGranted,
                    subtitle = if (notificationsGranted) {
                        "Granted — persistent background service & remote setup reopening enabled."
                    } else {
                        "Required on Android 13+ so the foreground daemon & 'Open Setup UI' command stay reliable."
                    },
                ) {
                    if (!notificationsGranted) {
                        Button(onClick = {
                            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }) { Text("Allow Notifications") }
                    }
                }
            }

            // 3. Battery Optimization & HyperOS Checklist
            ChecklistCard(
                title = "3. Battery Exemption & HyperOS Reliability",
                ok = batteryExempt,
                subtitle = if (batteryExempt) {
                    "Battery optimization exempt. Also enable HyperOS Autostart, Background Pop-up, and Lock in Recents."
                } else {
                    "Disable battery optimization so background alerts & check-ins never sleep."
                },
            ) {
                OutlinedButton(onClick = {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:${context.packageName}")
                    }
                    runCatching { context.startActivity(intent) }
                }) { Text("Request Battery Exemption") }
            }

            // 4. Overlay Permission + Local Test
            ChecklistCard(
                title = "4. On-Screen Alert Overlay (SYSTEM_ALERT_WINDOW)",
                ok = overlayGranted,
                subtitle = if (overlayGranted) "Granted — Banners & Hard Modals ready." else "Required for floating banners and full-screen modals.",
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!overlayGranted) {
                        OutlinedButton(onClick = {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}"),
                            )
                            runCatching { context.startActivity(intent) }
                        }) { Text("Open Overlay Settings") }

                        if (shizukuState == ShizukuState.RUNNING) {
                            Button(onClick = {
                                scope.launch {
                                    val ok = shizuku.grantOverlayViaShizuku()
                                    statusMessage = if (ok) "Overlay granted via Shizuku!" else "Shizuku grant failed"
                                    refreshTick++
                                }
                            }) { Text("Grant via Shizuku") }
                        }
                    } else {
                        OutlinedButton(onClick = {
                            runCatching {
                                AgentTransportService.start(context)
                                AgentTransportService.showTestOverlay(context)
                                statusMessage = "Triggered 10s local overlay banner test"
                            }
                        }) { Text("Test Overlay Banner") }
                    }
                }
            }

            // 5. Track A Device Admin Tamper Defense
            ChecklistCard(
                title = "5. Track A Uninstall & Tamper Defense (Device Admin)",
                ok = adminActive,
                subtitle = if (adminActive) {
                    "Active (${policy.trackName}). Disabling triggers immediate tamper_alert to parents."
                } else {
                    "Grays out Uninstall in Launcher/Settings & enables remote Lock Screen (Family Link compatible)."
                },
            ) {
                if (!adminActive) {
                    Button(onClick = {
                        runCatching { context.startActivity(policy.buildActivateAdminIntent()) }
                    }) { Text("Activate Device Admin") }
                }
            }

            // 6. Shizuku / kirizuku Silent Screen Capture
            ChecklistCard(
                title = "6. kirizuku / Shizuku Live Screen Capture",
                ok = shizukuState == ShizukuState.RUNNING,
                subtitle = when (shizukuState) {
                    ShizukuState.RUNNING -> "Connected (uid 2000) — Silent on-demand live view & snapshots ready."
                    ShizukuState.DENIED -> "Shizuku running but permission denied — tap Request Permission."
                    ShizukuState.STOPPED -> "Stopped — start kirizuku after reboot. Alerts, telemetry & lock screen continue working."
                },
            ) {
                OutlinedButton(onClick = {
                    shizuku.requestPermission()
                    shizuku.refreshState()
                    refreshTick++
                }) { Text("Request / Refresh Shizuku") }
            }

            // 7. Google Family Link Setup Reminders
            ChecklistCard(
                title = "7. Google Family Link Checklist (Parent Action)",
                ok = true,
                subtitle = "• In Google Family Link → App Limits: set KinConsole Agent to Unlimited Time.\n" +
                    "• In Google Family Link → Controls → Signed-in devices → [This Tablet] → enable Developer options so Wireless Debugging / kirizuku stays accessible.",
            ) {}

            // 8. Parent PIN & Hide Launcher Icon
            ChecklistCard(
                title = "8. Local Parent PIN & Hide App Icon",
                ok = config.parentPinHash.isNotBlank(),
                subtitle = "Set a Parent PIN to unlock Hard Modals locally and optionally hide the launcher icon after setup.",
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = pinInput,
                        onValueChange = { pinInput = it.filter(Char::isDigit).take(8) },
                        label = { Text("4–8 Digit Parent PIN") },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                    )
                    Button(onClick = {
                        if (pinInput.length >= 4) {
                            scope.launch {
                                repo.setParentPin(pinInput)
                                pinInput = ""
                                statusMessage = "Parent PIN saved."
                            }
                        }
                    }) { Text("Save PIN") }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Hide Launcher Icon", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Re-open anytime via Parent's 'Open Tablet Setup' button.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = iconHidden,
                        onCheckedChange = { hide ->
                            policy.setLauncherIconHidden(hide)
                            scope.launch { repo.setLauncherHidden(hide) }
                            refreshTick++
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ChecklistCard(
    title: String,
    ok: Boolean,
    subtitle: String,
    content: @Composable () -> Unit,
) {
    val indicatorColor = if (ok) Color(0xFF22C55E) else Color(0xFFF59E0B)
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Text(if (ok) "READY" else "ACTION", color = indicatorColor, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
            }
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
        }
    }
}
