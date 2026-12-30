package io.github.haseebicious.kinconsole.parent.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import io.github.haseebicious.kinconsole.parent.ChildDeviceState
import io.github.haseebicious.kinconsole.parent.ParentConsoleController
import io.github.haseebicious.kinconsole.parent.ParentUiState
import io.github.haseebicious.kinconsole.parent.SnapshotPreview
import io.github.haseebicious.kinconsole.protocol.AlertPayload
import io.github.haseebicious.kinconsole.shared.theme.KinConsoleTheme
import io.github.haseebicious.kinconsole.shared.webrtc.WebRtcCore
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ParentMainActivity : ComponentActivity() {
    private lateinit var controller: ParentConsoleController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Process-scoped singleton prevents rotation/recreation from tearing down Hotspot Host or WebSockets
        controller = ParentConsoleController.getInstance(applicationContext).also { it.initialize() }
        setContent {
            KinConsoleTheme {
                ParentConsoleApp(controller = controller)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        controller.refreshLocalNetworkInfo()
    }
}

private enum class ParentTab(val label: String, val icon: ImageVector) {
    FLEET("Fleet", Icons.Rounded.Devices),
    ALERTS("Alerts", Icons.Rounded.NotificationsActive),
    SETTINGS("Pairing & Host", Icons.Rounded.QrCode2),
}

@Composable
private fun ParentConsoleApp(controller: ParentConsoleController) {
    val state by controller.uiState.collectAsState()
    var activeTab by remember { mutableStateOf(ParentTab.FLEET) }
    var viewingDeviceId by remember { mutableStateOf<String?>(null) }
    var renamingDevice by remember { mutableStateOf<ChildDeviceState?>(null) }

    state.snapshotPreview?.let { snap ->
        SnapshotPreviewModal(
            snapshot = snap,
            onDismiss = { controller.dismissSnapshotPreview() },
        )
    }

    renamingDevice?.let { dev ->
        var draft by remember(dev.deviceId) { mutableStateOf(dev.deviceName) }
        AlertDialog(
            onDismissRequest = { renamingDevice = null },
            title = { Text("Rename Tablet") },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    label = { Text("Device Name") },
                    singleLine = true,
                )
            },
            confirmButton = {
                Button(onClick = {
                    controller.renameDevice(dev.deviceId, draft)
                    renamingDevice = null
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { renamingDevice = null }) { Text("Cancel") }
            },
        )
    }

    if (viewingDeviceId != null) {
        LiveViewerScreen(
            controller = controller,
            deviceId = viewingDeviceId!!,
            device = state.devices[viewingDeviceId!!],
            onClose = {
                controller.stopLiveView()
                viewingDeviceId = null
            },
        )
        return
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                ParentTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = activeTab == tab,
                        onClick = { activeTab = tab },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) },
                    )
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            state.activeTamperAlert?.let { banner ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF7F1D1D))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(banner, color = Color.White, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = { controller.dismissTamperBanner() }) {
                        Text("Dismiss", color = Color(0xFFFECACA))
                    }
                }
            }

            when (activeTab) {
                ParentTab.FLEET -> FleetHomeScreen(
                    state = state,
                    onRefresh = { controller.refreshLocalNetworkInfo() },
                    onWatch = { devId ->
                        viewingDeviceId = devId
                        controller.startLiveView(devId)
                    },
                    onSnapshot = { controller.requestSnapshot(it) },
                    onQuickPause = { controller.sendCommand(it, "pause_media") },
                    onQuickLock = { controller.sendCommand(it, "lock_screen") },
                    onDismissAlert = { controller.sendCommand(it, "dismiss_alert") },
                    onOpenSetupUi = { controller.sendCommand(it, "show_settings_ui") },
                    onPing = { controller.sendCommand(it, "ping") },
                    onRename = { renamingDevice = it },
                )
                ParentTab.ALERTS -> AlertComposerScreen(state = state, controller = controller)
                ParentTab.SETTINGS -> SettingsProvisioningScreen(state = state, controller = controller)
            }
        }
    }
}

@Composable
private fun SnapshotPreviewModal(
    snapshot: SnapshotPreview,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = MaterialTheme.shapes.large, tonalElevation = 6.dp) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Snapshot — ${snapshot.deviceName}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close")
                    }
                }
                Image(
                    bitmap = snapshot.bitmap.asImageBitmap(),
                    contentDescription = "Child screen snapshot",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .background(Color.Black, RoundedCornerShape(8.dp)),
                )
                Text(
                    buildString {
                        append("${snapshot.width}×${snapshot.height}")
                        if (!snapshot.savedPath.isNullOrBlank()) {
                            append(" · Saved to ${snapshot.savedPath}")
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun FleetHomeScreen(
    state: ParentUiState,
    onRefresh: () -> Unit,
    onWatch: (String) -> Unit,
    onSnapshot: (String) -> Unit,
    onQuickPause: (String) -> Unit,
    onQuickLock: (String) -> Unit,
    onDismissAlert: (String) -> Unit,
    onOpenSetupUi: (String) -> Unit,
    onPing: (String) -> Unit,
    onRename: (ChildDeviceState) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("KinConsole Parent", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            IconButton(onClick = onRefresh) {
                Icon(Icons.Rounded.Refresh, contentDescription = "Refresh")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.config.hasRealCloudBroker) {
                StatusPill(
                    "Cloud: ${state.cloudMode.name}",
                    if (state.cloudMode.name == "CLOUD") Color(0xFF22C55E) else Color(0xFFF59E0B),
                )
            }
            StatusPill(
                if (state.hotspotServerRunning) {
                    if (state.localHostIp.isNotBlank()) "Direct Host: ${state.localHostIp}" else "Direct Host: ON"
                } else {
                    "Direct Host: OFF"
                },
                if (state.hotspotServerRunning) Color(0xFF4F8CFF) else Color(0xFF64748B),
            )
        }
        state.lastAckBanner?.let { Text("✓ $it", color = Color(0xFF22C55E), style = MaterialTheme.typography.bodySmall) }
        state.lastSnapshotInfo?.let { Text(it, color = Color(0xFF93C5FD), style = MaterialTheme.typography.bodySmall) }

        if (state.devices.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("No paired tablets yet", fontWeight = FontWeight.SemiBold)
                    Text(
                        "Open the Pairing & Host tab to show the KC1: QR code and scan it from KinConsole Agent on your child's tablet. Works directly on Home Wi-Fi or Phone Hotspot — no cloud server required.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            state.devices.values.sortedByDescending { it.online }.forEach { dev ->
                DeviceFleetCard(
                    device = dev,
                    onWatch = { onWatch(dev.deviceId) },
                    onSnapshot = { onSnapshot(dev.deviceId) },
                    onPause = { onQuickPause(dev.deviceId) },
                    onLock = { onQuickLock(dev.deviceId) },
                    onDismissAlert = { onDismissAlert(dev.deviceId) },
                    onOpenSetupUi = { onOpenSetupUi(dev.deviceId) },
                    onPing = { onPing(dev.deviceId) },
                    onRename = { onRename(dev) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeviceFleetCard(
    device: ChildDeviceState,
    onWatch: () -> Unit,
    onSnapshot: () -> Unit,
    onPause: () -> Unit,
    onLock: () -> Unit,
    onDismissAlert: () -> Unit,
    onOpenSetupUi: () -> Unit,
    onPing: () -> Unit,
    onRename: () -> Unit,
) {
    val t = device.telemetry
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(device.deviceName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    IconButton(onClick = onRename, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Rounded.Edit, contentDescription = "Rename", modifier = Modifier.size(16.dp))
                    }
                }
                StatusPill(
                    if (device.online) "Online" else "Offline",
                    if (device.online) Color(0xFF22C55E) else Color(0xFF64748B),
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                StatusPill(
                    if (device.transportPath == "hotspot_direct") "Direct TLS" else "Cloud",
                    Color(0xFF4F8CFF),
                )
                val shiz = t?.shizukuState ?: "unknown"
                StatusPill(
                    "kirizuku: $shiz",
                    if (shiz == "running") Color(0xFF22C55E) else Color(0xFFF59E0B),
                )
                if (t != null && !t.deviceAdminActive) {
                    StatusPill("Admin Off", Color(0xFFEF4444))
                }
                if (t != null && !t.overlayGranted) {
                    StatusPill("Overlay Off", Color(0xFFF59E0B))
                }
            }
            if (t != null) {
                Text(
                    "Battery: ${t.batteryPct}%${if (t.isCharging) " ⚡" else ""} · Screen: ${if (t.screenOn) "On" else "Off"} · App: ${t.foregroundPkg.ifBlank { "—" }}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onWatch, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Watch Live")
                }
                OutlinedButton(onClick = onSnapshot) {
                    Icon(Icons.Rounded.CameraAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Snapshot")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onPause, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Pause")
                }
                OutlinedButton(
                    onClick = onLock,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFCA5A5)),
                ) {
                    Icon(Icons.Rounded.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Lock")
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AssistChip(onClick = onPing, label = { Text("Refresh Status") })
                AssistChip(onClick = onDismissAlert, label = { Text("Clear Alert") })
                AssistChip(onClick = onOpenSetupUi, label = { Text("Open Tablet Setup") })
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LiveViewerScreen(
    controller: ParentConsoleController,
    deviceId: String,
    device: ChildDeviceState?,
    onClose: () -> Unit,
) {
    val stats by controller.viewer.stats.collectAsState()
    var selectedHeight by remember { mutableIntStateOf(720) }
    var selectedFps by remember { mutableIntStateOf(15) }
    var selectedCodec by remember { mutableStateOf("H265") }
    var volumePct by remember { mutableFloatStateOf(40f) }
    var showControls by remember { mutableStateOf(true) }

    BackHandler(onBack = onClose)

    Column(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clickable { showControls = !showControls },
        ) {
            var rendererRef by remember { mutableStateOf<SurfaceViewRenderer?>(null) }
            DisposableEffect(Unit) {
                onDispose {
                    controller.viewer.attachSink(null)
                    rendererRef?.release()
                }
            }
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    SurfaceViewRenderer(ctx).apply {
                        keepScreenOn = true
                        init(WebRtcCore.getEglBase().eglBaseContext, null)
                        setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                        setEnableHardwareScaler(true)
                        rendererRef = this
                        controller.viewer.attachSink(this)
                    }
                },
            )

            // Top overlay bar padded below status bar so HUD and Close never collide with system icons
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .align(Alignment.TopCenter),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${stats.codec} · ${stats.resolution} · ${stats.fps}fps · ${stats.bitrateKbps}kbps · ICE:${stats.iceRoute}",
                    color = Color(0xFFDBEAFE),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .background(Color(0xD90B0F17), RoundedCornerShape(999.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = onClose,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xE6EF4444)),
                ) { Text("Close") }
            }

            stats.error?.let { err ->
                Text(
                    text = err,
                    color = Color(0xFFFECACA),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 24.dp)
                        .background(Color(0xE67F1D1D), RoundedCornerShape(10.dp))
                        .padding(14.dp),
                )
            }
        }

        if (showControls) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(device?.deviceName ?: deviceId, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Text("Tap video for fullscreen", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf(540, 720, 900).forEach { h ->
                            AssistChip(
                                onClick = {
                                    selectedHeight = h
                                    controller.startLiveView(deviceId, maxHeight = h, maxFps = selectedFps, preferredCodec = selectedCodec)
                                },
                                label = { Text(if (selectedHeight == h) "✓ ${h}p" else "${h}p") },
                            )
                        }
                        listOf(10, 15, 20).forEach { fps ->
                            AssistChip(
                                onClick = {
                                    selectedFps = fps
                                    controller.startLiveView(deviceId, maxHeight = selectedHeight, maxFps = fps, preferredCodec = selectedCodec)
                                },
                                label = { Text(if (selectedFps == fps) "✓ ${fps}fps" else "${fps}fps") },
                            )
                        }
                        listOf("H265", "H264").forEach { codec ->
                            AssistChip(
                                onClick = {
                                    selectedCodec = codec
                                    controller.startLiveView(deviceId, maxHeight = selectedHeight, maxFps = selectedFps, preferredCodec = codec)
                                },
                                label = { Text(if (selectedCodec == codec) "✓ $codec" else codec) },
                            )
                        }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        OutlinedButton(onClick = { controller.requestSnapshot(deviceId) }) { Text("Snapshot") }
                        OutlinedButton(onClick = {
                            controller.sendAlert(
                                deviceId,
                                AlertPayload(tier = "soft_banner", title = "Wrap up in 2 min", body = "2 minutes left.", durationSec = 120, ttsText = "2 minutes left"),
                            )
                        }) { Text("2m Banner") }
                        OutlinedButton(onClick = {
                            controller.sendAlert(
                                deviceId,
                                AlertPayload(tier = "hard_modal", title = "Pause now", body = "Please pause and check in.", durationSec = 60, ttsText = "Please pause now", soundProfile = "urgent"),
                            )
                        }) { Text("Hard Modal") }
                        OutlinedButton(onClick = { controller.sendCommand(deviceId, "pause_media") }) { Text("Pause") }
                        OutlinedButton(
                            onClick = { controller.sendCommand(deviceId, "lock_screen") },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFCA5A5)),
                        ) { Text("Lock") }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Vol ${volumePct.toInt()}%", style = MaterialTheme.typography.labelSmall)
                        Slider(value = volumePct, onValueChange = { volumePct = it }, valueRange = 0f..100f, modifier = Modifier.weight(1f))
                        OutlinedButton(onClick = { controller.sendCommand(deviceId, "set_volume", mapOf("percent" to volumePct.toInt().toString())) }) { Text("Apply") }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AlertComposerScreen(state: ParentUiState, controller: ParentConsoleController) {
    var title by remember { mutableStateOf("Dinner in 5 min") }
    var body by remember { mutableStateOf("Please save your game and come downstairs in 5 minutes.") }
    var durationSec by remember { mutableStateOf("300") }
    var isHardModal by remember { mutableStateOf(false) }
    var speakTts by remember { mutableStateOf(true) }
    var targetId by remember { mutableStateOf("broadcast") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Alert & Countdown Composer", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AssistChip(
                onClick = { title = "Dinner in 5 min"; body = "Please wrap up in 5 minutes."; durationSec = "300"; isHardModal = false },
                label = { Text("Dinner in 5 min") },
            )
            AssistChip(
                onClick = { title = "Wrap up in 2 min"; body = "2 minutes remaining."; durationSec = "120"; isHardModal = false },
                label = { Text("Wrap up in 2 min") },
            )
            AssistChip(
                onClick = { title = "Pause & come downstairs"; body = "Please pause now and come downstairs."; durationSec = "60"; isHardModal = true },
                label = { Text("Pause & come downstairs") },
            )
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AssistChip(onClick = { targetId = "broadcast" }, label = { Text(if (targetId == "broadcast") "✓ All Tablets" else "All Tablets") })
            state.devices.values.forEach { d ->
                AssistChip(
                    onClick = { targetId = d.deviceId },
                    label = { Text(if (targetId == d.deviceId) "✓ ${d.deviceName}" else d.deviceName) },
                )
            }
        }

        OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Alert Title") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = body, onValueChange = { body = it }, label = { Text("Message Body") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            value = durationSec,
            onValueChange = { durationSec = it.filter(Char::isDigit) },
            label = { Text("Countdown Duration (seconds)") },
            modifier = Modifier.fillMaxWidth(),
        )

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Hard Full-Screen Modal (Blocking)")
            Switch(checked = isHardModal, onCheckedChange = { isHardModal = it })
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Speak via Text-to-Speech")
            Switch(checked = speakTts, onCheckedChange = { speakTts = it })
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                modifier = Modifier.weight(1f),
                onClick = {
                    controller.sendAlert(
                        targetId,
                        AlertPayload(
                            tier = if (isHardModal) "hard_modal" else "soft_banner",
                            title = title,
                            body = body,
                            durationSec = durationSec.toIntOrNull()?.coerceIn(10, 3600) ?: 60,
                            ttsText = if (speakTts) "$title. $body" else null,
                            requireAck = true,
                            soundProfile = if (isHardModal) "urgent" else "chime",
                        ),
                    )
                },
            ) { Text("Send Alert") }

            OutlinedButton(
                onClick = { controller.sendCommand(targetId, "dismiss_alert") },
            ) { Text("Clear") }
        }

        state.lastAckBanner?.let {
            Text("✓ $it", color = Color(0xFF22C55E), fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun SettingsProvisioningScreen(state: ParentUiState, controller: ParentConsoleController) {
    val clipboard = LocalClipboardManager.current
    var brokerWss by remember(state.config.brokerWss) { mutableStateOf(if (state.config.hasRealCloudBroker) state.config.brokerWss else "") }
    var householdId by remember(state.config.householdId) { mutableStateOf(state.config.householdId.ifBlank { "home-default" }) }
    var enrollToken by remember { mutableStateOf("") }
    var deviceName by remember(state.config.deviceName) { mutableStateOf(state.config.deviceName) }
    var copiedNotice by remember { mutableStateOf(false) }

    val qrBitmap = remember(state.pairingQrString) { QrCodeBitmap.generate(state.pairingQrString, 560) }
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Settings & Offline QR Provisioning", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text("Parent Device ID: ${state.parentDeviceId}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        // Local Wi-Fi & Road-Trip Hotspot Direct Mode Host (Zero Cloud Server Required)
        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Local Wi-Fi & Hotspot Direct Host", fontWeight = FontWeight.SemiBold)
                    Text(
                        if (state.localHostIp.isNotBlank()) {
                            "Listening on wss://${state.localHostIp}:8443 — works on Home Wi-Fi & Phone Hotspot with no cloud server."
                        } else {
                            "Runs local pinned-TLS server on port 8443 for Home Wi-Fi & Road-Trip Hotspot (no cloud server needed)."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = state.hotspotServerRunning,
                    onCheckedChange = { controller.setHotspotHostEnabled(it) },
                )
            }
        }

        // Pairing QR Code Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Pair Child Tablet (Scan from KinConsole Agent)", fontWeight = FontWeight.SemiBold)
                if (qrBitmap != null) {
                    Image(
                        bitmap = qrBitmap.asImageBitmap(),
                        contentDescription = "KinConsole Pairing QR Code",
                        modifier = Modifier.size(220.dp),
                    )
                }
                Text(
                    "Cert Pin: ${state.hotspotCertSha256.take(20)}… · IP: ${state.localHostIp.ifBlank { "Hotspot Gateway" }}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            copiedNotice = false
                            controller.regeneratePairingQr()
                        },
                    ) { Text("Refresh QR", maxLines = 1) }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            clipboard.setText(AnnotatedString(state.pairingQrString))
                            copiedNotice = true
                        },
                    ) { Text("Copy Code", maxLines = 1) }
                }
                if (copiedNotice) {
                    Text(
                        "✓ Copied pairing code to clipboard",
                        color = Color(0xFF22C55E),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        // Optional Cloud Broker Setup
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Optional: Remote Cloud Server (OCI Broker)", fontWeight = FontWeight.SemiBold)
                Text(
                    "Leave blank if you only use Home Wi-Fi or Phone Hotspot. Only needed to view tablets from work/4G/5G or a PC browser.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = brokerWss,
                    onValueChange = { brokerWss = it },
                    label = { Text("Broker WSS URL (optional, e.g. wss://kc.yourdomain.com/ws)") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(value = householdId, onValueChange = { householdId = it }, label = { Text("Household ID") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = deviceName, onValueChange = { deviceName = it }, label = { Text("Parent Device Name") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = enrollToken, onValueChange = { enrollToken = it }, label = { Text("Initial Enrollment Token (first cloud setup)") }, modifier = Modifier.fillMaxWidth())
                Button(onClick = {
                    controller.saveCloudBrokerConfig(brokerWss, householdId, enrollToken, deviceName)
                    enrollToken = ""
                }) { Text("Save Settings") }
            }
        }

        // Paired Devices Management
        if (state.devices.isNotEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Paired Devices (Persisted)", fontWeight = FontWeight.SemiBold)
                    state.devices.values.forEach { d ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("${d.deviceName} (${d.deviceId.take(8)})", style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { controller.revokeLocalDevice(d.deviceId) }) {
                                Text("Revoke", color = Color(0xFFEF4444))
                            }
                        }
                    }
                }
            }
        }

        // Tamper & Event Log
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Tamper & Event Log", fontWeight = FontWeight.SemiBold)
                if (state.events.isEmpty()) {
                    Text("No events recorded yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    state.events.take(25).forEach { ev ->
                        Text(
                            "${timeFmt.format(Date(ev.ts))} [${ev.type}] ${ev.summary}",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (ev.isTamper) Color(0xFFFCA5A5) else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusPill(text: String, color: Color) {
    Text(
        text = text,
        color = color,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
            .background(color.copy(alpha = 0.14f), RoundedCornerShape(999.dp))
            .padding(horizontal = 9.dp, vertical = 3.dp),
    )
}
