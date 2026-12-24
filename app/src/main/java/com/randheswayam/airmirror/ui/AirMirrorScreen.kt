// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 TAN GLOBUS AI

package com.randheswayam.airmirror.ui

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.randheswayam.airmirror.model.ConnectionState
import com.randheswayam.airmirror.model.DiscoveredPc
import com.randheswayam.airmirror.model.MirrorConfig
import com.randheswayam.airmirror.model.QualityPreset
import com.randheswayam.airmirror.model.ResolutionPreset
import com.randheswayam.airmirror.model.StreamStats
import com.randheswayam.airmirror.model.VideoCodec
import com.randheswayam.airmirror.privacy.GameGuard
import com.randheswayam.airmirror.protocol.AirMirrorProtocol
import com.randheswayam.airmirror.ui.theme.Live
import com.randheswayam.airmirror.ui.theme.Warn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.graphics.Color
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AirMirrorScreen(
    stats: StreamStats,
    config: MirrorConfig,
    pairedPcs: List<DiscoveredPc>,
    discoveredPcs: List<DiscoveredPc>,
    keyMapperEnabled: Boolean,
    guard: GameGuard.State,
    onToggleGamesOnly: (Boolean) -> Unit,
    loadApps: suspend () -> List<GameGuard.AppEntry>,
    onSetGame: (packageName: String, isGame: Boolean) -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onConfigChange: (MirrorConfig) -> Unit,
    onConnectPc: (pc: DiscoveredPc, pairingCode: String) -> Unit,
    onRemovePairedPc: (host: String) -> Unit,
    onRefreshDiscovery: () -> Unit,
    onStopMirroring: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var pairingTarget by remember { mutableStateOf<DiscoveredPc?>(null) }
    var showManualIpDialog by remember { mutableStateOf(false) }
    var showGamesDialog by remember { mutableStateOf(false) }

    val isStreamingOrConnecting = stats.state != ConnectionState.DISCONNECTED &&
        stats.state != ConnectionState.ERROR &&
        stats.state != ConnectionState.PAIRING_REQUIRED

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(
                    text = "GlobusMirror",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "Low-latency game streaming to your PC",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                imageVector = if (stats.state == ConnectionState.STREAMING) {
                    Icons.Default.CastConnected
                } else {
                    Icons.Default.Cast
                },
                contentDescription = null,
                tint = if (stats.state == ConnectionState.STREAMING) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }

        // Live Status Card
        StatusCard(
            stats = stats,
            onStopMirroring = onStopMirroring,
            onAllowPausedApp = { pkg -> onSetGame(pkg, true) },
            onOpenAccessibilitySettings = onOpenAccessibilitySettings,
        )

        GamesOnlyCard(
            guard = guard,
            accessibilityOn = keyMapperEnabled,
            onToggle = onToggleGamesOnly,
            onManage = { showGamesDialog = true },
            onOpenAccessibilitySettings = onOpenAccessibilitySettings,
        )

        // Saved / Paired PCs
        if (pairedPcs.isNotEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Paired PCs",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    pairedPcs.forEach { pc ->
                        PcRow(
                            pc = pc,
                            enabled = !isStreamingOrConnecting,
                            onConnect = {
                                val token = pc.authToken
                                if (!token.isNullOrBlank()) {
                                    onConnectPc(pc, token)
                                } else {
                                    pairingTarget = pc
                                }
                            },
                            onDelete = { onRemovePairedPc(pc.host) },
                        )
                    }
                }
            }
        }

        // Wired (USB) connection: available when the PC receiver has set up `adb reverse`.
        var usbTunnelReady by remember { mutableStateOf(false) }
        LaunchedEffect(isStreamingOrConnecting) {
            while (!isStreamingOrConnecting) {
                usbTunnelReady = withContext(Dispatchers.IO) {
                    try {
                        Socket().use {
                            it.connect(InetSocketAddress("127.0.0.1", AirMirrorProtocol.DEFAULT_CONTROL_PORT), 220)
                            true
                        }
                    } catch (_: Exception) {
                        false
                    }
                }
                delay(800)
            }
        }
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Usb,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "USB cable (lowest latency)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (usbTunnelReady) {
                    val savedUsb = pairedPcs.firstOrNull { it.host == "127.0.0.1" }
                    val usbPc = DiscoveredPc(
                        name = "PC via USB",
                        host = "127.0.0.1",
                        port = AirMirrorProtocol.DEFAULT_CONTROL_PORT,
                        authToken = savedUsb?.authToken,
                    )
                    PcRow(
                        pc = usbPc,
                        enabled = !isStreamingOrConnecting,
                        onConnect = {
                            val token = usbPc.authToken
                            if (!token.isNullOrBlank()) onConnectPc(usbPc, token) else pairingTarget = usbPc
                        },
                        onDelete = null,
                    )
                } else {
                    Text(
                        text = "Plug in the USB cable, enable USB debugging (Developer options) and allow this PC. " +
                            "The GlobusMirror PC receiver sets up the connection automatically.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // Discovered PCs on LAN
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Wifi,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Discovered Offline (Wi-Fi / Hotspot)",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Row {
                        TextButton(onClick = { showManualIpDialog = true }) {
                            Text("Manual IP")
                        }
                        IconButton(onClick = onRefreshDiscovery) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                        }
                    }
                }

                val pairedByHost = pairedPcs.associateBy { it.host }
                val mergedDiscovered = discoveredPcs.map { d ->
                    pairedByHost[d.host]?.let { saved ->
                        d.copy(authToken = saved.authToken)
                    } ?: d
                }

                if (mergedDiscovered.isEmpty()) {
                    Text(
                        text = "Searching offline on Wi-Fi, Phone Hotspot, or USB Tethering…\nNo internet needed — connect both devices to the same Wi-Fi or Hotspot.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    mergedDiscovered.forEach { pc ->
                        PcRow(
                            pc = pc,
                            enabled = !isStreamingOrConnecting,
                            onConnect = {
                                val token = pc.authToken
                                if (!token.isNullOrBlank()) {
                                    onConnectPc(pc, token)
                                } else {
                                    pairingTarget = pc
                                }
                            },
                            onDelete = null,
                        )
                    }
                }
            }
        }

        // KeyMapper (PC Keyboard & Mouse Control)
        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Keyboard, mouse & controller",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (keyMapperEnabled) {
                            "On: play with your PC's keyboard, mouse or a controller (F7 on the PC)"
                        } else {
                            "Turn on GlobusMirror in Accessibility to play from your PC"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (keyMapperEnabled) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = onOpenAccessibilitySettings) {
                    Text(if (keyMapperEnabled) "Settings" else "Enable")
                }
            }
        }

        // Stream Settings
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Stream Settings",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )

                Text("Quality Type", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(QualityPreset.PERFORMANCE, QualityPreset.HD, QualityPreset.FHD).forEach { preset ->
                        FilterChip(
                            selected = config.qualityPreset == preset,
                            onClick = {
                                onConfigChange(
                                    config.copy(
                                        qualityPreset = preset,
                                        resolution = preset.resolution,
                                        fps = preset.fps,
                                        bitrateMbps = preset.bitrateMbps,
                                    ),
                                )
                            },
                            enabled = true, // settings apply live while streaming
                            label = { Text(preset.label) },
                        )
                    }
                }

                Text("Resolution", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ResolutionPreset.entries.forEach { preset ->
                        FilterChip(
                            selected = config.resolution == preset,
                            onClick = {
                                val recommendedMbps = when (preset) {
                                    ResolutionPreset.P720 -> 6
                                    ResolutionPreset.P1080 -> 10
                                    ResolutionPreset.P1440 -> 16
                                    ResolutionPreset.P2160 -> 24
                                }
                                onConfigChange(
                                    config.copy(
                                        qualityPreset = QualityPreset.CUSTOM,
                                        resolution = preset,
                                        bitrateMbps = recommendedMbps,
                                    ),
                                )
                            },
                            enabled = true,
                            label = { Text(preset.label) },
                        )
                    }
                }

                Text("Frame Rate", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0, 30, 60, 90, 120).forEach { fps ->
                        FilterChip(
                            selected = config.fps == fps,
                            onClick = {
                                onConfigChange(
                                    config.copy(
                                        qualityPreset = QualityPreset.CUSTOM,
                                        fps = fps,
                                    ),
                                )
                            },
                            enabled = true, // settings apply live while streaming
                            label = { Text(if (fps == 0) "Auto" else "$fps fps") },
                        )
                    }
                }

                Text("Video Codec", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VideoCodec.entries.forEach { codec ->
                        FilterChip(
                            selected = config.codec == codec,
                            onClick = { onConfigChange(config.copy(codec = codec)) },
                            enabled = true, // settings apply live while streaming
                            label = { Text(codec.label) },
                        )
                    }
                }

                Column {
                    Text(
                        text = "Bitrate: ${config.bitrateMbps} Mbps",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Slider(
                        value = config.bitrateMbps.toFloat(),
                        onValueChange = {
                            onConfigChange(config.copy(bitrateMbps = it.roundToInt().coerceIn(4, 30)))
                        },
                        valueRange = 4f..30f,
                        steps = 25,
                        enabled = true, // settings apply live while streaming
                    )
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Capture Internal Audio",
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Text(
                                text = "Streams game audio (Android 10+, if game allows)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = config.captureAudio,
                            onCheckedChange = { onConfigChange(config.copy(captureAudio = it)) },
                            enabled = true, // settings apply live while streaming
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
    }

    pairingTarget?.let { target ->
        PairingCodeDialog(
            pc = target,
            onDismiss = { pairingTarget = null },
            onConfirm = { code ->
                pairingTarget = null
                onConnectPc(target, code)
            },
        )
    }

    if (showGamesDialog) {
        ManageGamesDialog(
            loadApps = loadApps,
            onSetGame = onSetGame,
            onDismiss = { showGamesDialog = false },
        )
    }
    if (showManualIpDialog) {
        ManualIpDialog(
            defaultPort = config.controlPort,
            pairedPcs = pairedPcs,
            onDismiss = { showManualIpDialog = false },
            onConnect = { host, port, codeOrToken ->
                showManualIpDialog = false
                val pc = DiscoveredPc(name = host, host = host, port = port)
                onConnectPc(pc, codeOrToken)
            },
        )
    }
}

@Composable
private fun StatusCard(
    stats: StreamStats,
    onStopMirroring: () -> Unit,
    onAllowPausedApp: (String) -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
) {
    val containerColor = when (stats.state) {
        ConnectionState.STREAMING ->
            if (stats.privacyPaused) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.primaryContainer
        ConnectionState.RECONNECTING, ConnectionState.CONNECTING -> MaterialTheme.colorScheme.secondaryContainer
        ConnectionState.ERROR, ConnectionState.PAIRING_REQUIRED -> MaterialTheme.colorScheme.errorContainer
        ConnectionState.DISCONNECTED -> MaterialTheme.colorScheme.surfaceVariant
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val statusTitle = when (stats.state) {
                ConnectionState.DISCONNECTED -> "Ready to Mirror"
                ConnectionState.CONNECTING -> "Connecting to ${stats.pcName}…"
                ConnectionState.PAIRING_REQUIRED -> "Pairing Required"
                ConnectionState.STREAMING ->
                    if (stats.privacyPaused) "Paused for privacy" else "Live on ${stats.pcName}"
                ConnectionState.RECONNECTING -> "Reconnecting (Attempt ${stats.reconnectAttempt})…"
                ConnectionState.ERROR -> "Connection Error"
            }

            Text(
                text = statusTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )

            if (stats.state == ConnectionState.STREAMING && stats.transport.isNotBlank()) {
                val backupReady = stats.wifiBackupReady
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AssistChip(
                        onClick = {},
                        label = { Text(stats.transport) },
                        leadingIcon = {
                            Icon(
                                if (stats.transport == "USB") Icons.Default.Usb else Icons.Default.Wifi,
                                contentDescription = null,
                            )
                        },
                    )
                    if (stats.transport == "USB" && backupReady != null) {
                        AssistChip(
                            onClick = {},
                            label = { Text(if (backupReady) "Wi-Fi backup ready" else "No Wi-Fi backup") },
                            colors = AssistChipDefaults.assistChipColors(
                                labelColor = if (backupReady) Live else Warn,
                            ),
                        )
                    }
                }
                if (stats.transport == "USB" && backupReady == false) {
                    Text(
                        text = "Unplugging the cable will stop the stream. Connect the phone to the same Wi-Fi " +
                            "(or hotspot) as the PC to keep playing when the cable comes out.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Warn,
                    )
                }
            }
            if (stats.state == ConnectionState.STREAMING && stats.privacyPaused) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Lock, contentDescription = null, tint = Warn)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Your PC shows a black screen because ${stats.pausedAppLabel ?: "this app"} " +
                            "is not a game. Open a game to resume.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                }
                val pkg = stats.pausedAppPackage
                if (pkg != null && pkg != "com.randheswayam.airmirror") {
                    TextButton(onClick = { onAllowPausedApp(pkg) }) {
                        Text("${stats.pausedAppLabel ?: pkg} is a game: allow it")
                    }
                }
            }

            if (stats.state == ConnectionState.STREAMING) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    StatBadge("FPS", "${stats.fps}")
                    StatBadge("Bitrate", "%.1f Mbps".format(stats.bitrateKbps / 1000f))
                    StatBadge("RTT", "${stats.latencyMs} ms")
                    StatBadge("Dropped", "${stats.droppedFrames}")
                }
            }

            stats.inputProblem?.let { problem ->
                Text(
                    text = problem,
                    style = MaterialTheme.typography.bodySmall,
                    color = Warn,
                )
                Button(onClick = onOpenAccessibilitySettings) { Text("Turn on PC controls") }
            }
            stats.errorMessage?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }

            if (stats.state != ConnectionState.DISCONNECTED &&
                stats.state != ConnectionState.ERROR &&
                stats.state != ConnectionState.PAIRING_REQUIRED
            ) {
                Button(
                    onClick = onStopMirroring,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Stop, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Stop Mirroring")
                }
            }
        }
    }
}

@Composable
private fun StatBadge(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun PcRow(
    pc: DiscoveredPc,
    enabled: Boolean,
    onConnect: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f),
        ) {
            Icon(Icons.Default.Computer, contentDescription = null)
            Spacer(Modifier.width(12.dp))
            Column {
                Text(pc.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                Text(
                    text = "${pc.host}:${pc.port}" + if (pc.isPaired) " • Paired" else " • Needs code",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onDelete != null) {
                IconButton(onClick = onDelete, enabled = enabled) {
                    Icon(Icons.Default.DeleteOutline, contentDescription = "Unpair")
                }
            }
            OutlinedButton(onClick = onConnect, enabled = enabled) {
                Text(if (pc.isPaired) "Connect" else "Pair")
            }
        }
    }
}

@Composable
private fun PairingCodeDialog(
    pc: DiscoveredPc,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var code by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Pair with ${pc.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Enter the 6-digit pairing code displayed in the GlobusMirror PC Receiver window.")
                OutlinedTextField(
                    value = code,
                    onValueChange = { if (it.length <= 6) code = it.filter(Char::isDigit) },
                    label = { Text("6-digit code") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(code) },
                enabled = code.length == 6,
            ) {
                Text("Pair & Mirror")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
private fun ManualIpDialog(
    defaultPort: Int,
    pairedPcs: List<DiscoveredPc>,
    onDismiss: () -> Unit,
    onConnect: (host: String, port: Int, code: String) -> Unit,
) {
    var host by remember { mutableStateOf("") }
    var portStr by remember { mutableStateOf(defaultPort.toString()) }
    var code by remember { mutableStateOf("") }
    val savedToken = pairedPcs.firstOrNull { it.host == host }?.authToken

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Connect by Offline LAN IP") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it.trim() },
                    label = { Text("PC LAN IP (e.g. 192.168.43.10)") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = portStr,
                    onValueChange = { portStr = it.filter(Char::isDigit) },
                    label = { Text("Control Port") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                OutlinedTextField(
                    value = code,
                    onValueChange = { if (it.length <= 6) code = it.filter(Char::isDigit) },
                    label = {
                        Text(if (!savedToken.isNullOrBlank()) "Already paired (code optional)" else "6-digit Pairing Code")
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val port = portStr.toIntOrNull() ?: AirMirrorProtocol.DEFAULT_CONTROL_PORT
                    val auth = if (code.length == 6) code else (savedToken ?: code)
                    onConnect(host, port, auth)
                },
                enabled = host.isNotBlank() && (code.length == 6 || !savedToken.isNullOrBlank()),
            ) {
                Text("Connect")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}


@Composable
private fun GamesOnlyCard(
    guard: GameGuard.State,
    accessibilityOn: Boolean,
    onToggle: (Boolean) -> Unit,
    onManage: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.SportsEsports, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Games-only privacy",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Leave your game and the PC goes black and silent. Chats, notifications and " +
                            "other apps are never streamed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = guard.enabled, onCheckedChange = onToggle)
            }
            if (guard.enabled && !accessibilityOn) {
                Text(
                    text = "Needs GlobusMirror turned on in Accessibility to know when you leave a game. " +
                        "Until then everything on screen is streamed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Warn,
                )
                OutlinedButton(onClick = onOpenAccessibilitySettings) { Text("Turn on in Accessibility") }
            } else if (guard.enabled && guard.foregroundLabel != null) {
                Text(
                    text = if (guard.foregroundIsGame) "Now streaming: ${guard.foregroundLabel}"
                    else "Paused: ${guard.foregroundLabel} is not a game",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (guard.foregroundIsGame) Live else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (guard.enabled) {
                TextButton(onClick = onManage) { Text("Manage games") }
            }
        }
    }
}

@Composable
private fun ManageGamesDialog(
    loadApps: suspend () -> List<GameGuard.AppEntry>,
    onSetGame: (String, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var apps by remember { mutableStateOf<List<GameGuard.AppEntry>?>(null) }
    LaunchedEffect(Unit) { apps = loadApps() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Games") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Ticked apps are streamed. Games are found automatically; tick any app the " +
                        "detection missed, or untick one you don't want shown.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                val list = apps
                if (list == null) {
                    Text("Loading apps...")
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 420.dp)) {
                        items(list, key = { it.packageName }) { app ->
                            var checked by remember(app.packageName) { mutableStateOf(app.isGame) }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = {
                                        checked = it
                                        onSetGame(app.packageName, it)
                                    },
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(app.label, style = MaterialTheme.typography.bodyMedium)
                                    if (app.autoDetected) {
                                        Text(
                                            "Detected as a game",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color(0xFF6ED2FF),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}
