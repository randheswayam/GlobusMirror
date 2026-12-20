// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 TAN GLOBUS AI

package com.randheswayam.airmirror

import com.randheswayam.airmirror.privacy.GameGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.randheswayam.airmirror.data.MirrorPreferences
import com.randheswayam.airmirror.discovery.NsdDiscoveryManager
import com.randheswayam.airmirror.input.AirMirrorAccessibilityService
import com.randheswayam.airmirror.model.ConnectionState
import com.randheswayam.airmirror.model.DiscoveredPc
import com.randheswayam.airmirror.model.MirrorConfig
import com.randheswayam.airmirror.protocol.AirMirrorProtocol
import com.randheswayam.airmirror.service.MirrorForegroundService
import com.randheswayam.airmirror.service.MirrorStateHolder
import com.randheswayam.airmirror.ui.AirMirrorScreen
import com.randheswayam.airmirror.ui.theme.AirMirrorTheme

class MainActivity : ComponentActivity() {

    private lateinit var prefs: MirrorPreferences
    private lateinit var discoveryManager: NsdDiscoveryManager

    private var configState by mutableStateOf(MirrorConfig())
    private var pairedPcsState by mutableStateOf<List<DiscoveredPc>>(emptyList())
    private var keyMapperEnabledState by mutableStateOf(false)

    private var pendingTarget: Pair<DiscoveredPc, String>? = null

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val target = pendingTarget
        pendingTarget = null
        if (result.resultCode == Activity.RESULT_OK && result.data != null && target != null) {
            val (pc, codeOrToken) = target
            val serviceIntent = Intent(this, MirrorForegroundService::class.java).apply {
                action = MirrorForegroundService.ACTION_START
                putExtra(MirrorForegroundService.EXTRA_PC_NAME, pc.name)
                putExtra(MirrorForegroundService.EXTRA_PC_HOST, pc.host)
                putExtra(MirrorForegroundService.EXTRA_PC_PORT, pc.port)
                putExtra(MirrorForegroundService.EXTRA_PAIRING_CODE, codeOrToken)
                putExtra(MirrorForegroundService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(MirrorForegroundService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        pendingTarget?.let {
            launchMediaProjectionPrompt()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        prefs = MirrorPreferences(this)
        GameGuard.init(this)
        discoveryManager = NsdDiscoveryManager(this)
        configState = prefs.loadConfig()
        pairedPcsState = prefs.loadPairedPcs()

        setContent {
            AirMirrorTheme {
                val stats by MirrorStateHolder.stats.collectAsState()
                val discovered by discoveryManager.discoveredPcs.collectAsState()
                val guard by GameGuard.state.collectAsState()

                LaunchedEffect(stats.state) {
                    pairedPcsState = prefs.loadPairedPcs()
                    configState = prefs.loadConfig()
                }

                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    AirMirrorScreen(
                        stats = stats,
                        config = configState,
                        pairedPcs = pairedPcsState,
                        discoveredPcs = discovered,
                        keyMapperEnabled = keyMapperEnabledState,
                        guard = guard,
                        onToggleGamesOnly = { GameGuard.setEnabled(this, it) },
                        loadApps = { withContext(Dispatchers.Default) { GameGuard.listApps(this@MainActivity) } },
                        onSetGame = { pkg, isGame -> GameGuard.setGame(this, pkg, isGame) },
                        onOpenAccessibilitySettings = {
                            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        },
                        onConfigChange = { updated ->
                            configState = updated
                            prefs.saveConfig(updated)
                            val live = MirrorStateHolder.stats.value.state
                            if (live == ConnectionState.STREAMING || live == ConnectionState.RECONNECTING) {
                                startService(
                                    Intent(this, MirrorForegroundService::class.java).apply {
                                        action = MirrorForegroundService.ACTION_APPLY_CONFIG
                                    },
                                )
                            }
                        },
                        onConnectPc = { pc, codeOrToken ->
                            beginMirroring(pc, codeOrToken)
                        },
                        onRemovePairedPc = { host ->
                            prefs.removePairedPc(host)
                            pairedPcsState = prefs.loadPairedPcs()
                        },
                        onRefreshDiscovery = {
                            discoveryManager.stopDiscovery()
                            discoveryManager.startDiscovery()
                        },
                        onStopMirroring = {
                            startService(
                                Intent(this, MirrorForegroundService::class.java).apply {
                                    action = MirrorForegroundService.ACTION_STOP
                                },
                            )
                        },
                        modifier = Modifier.padding(innerPadding),
                    )
                }
            }
        }

        handleUsbProvisionIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUsbProvisionIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        pairedPcsState = prefs.loadPairedPcs()
        configState = prefs.loadConfig()
        keyMapperEnabledState = AirMirrorAccessibilityService.isEnabled(this)
        discoveryManager.startDiscovery()
    }

    override fun onStop() {
        discoveryManager.stopDiscovery()
        super.onStop()
    }

    /**
     * Triggered automatically by GlobusMirror PC Receiver over ADB as soon as a USB cable is plugged in.
     * Pre-pairs both USB (127.0.0.1) and offline Wi-Fi (pc_lan_ip) with zero 6-digit code entry.
     */
    private fun handleUsbProvisionIntent(intent: Intent?) {
        val usbToken = intent?.getStringExtra("usb_token")?.takeIf { it.isNotBlank() } ?: return
        val pcName = intent.getStringExtra("pc_name")?.takeIf { it.isNotBlank() } ?: "PC"
        val pcPort = intent.getIntExtra("pc_port", AirMirrorProtocol.DEFAULT_CONTROL_PORT)
        val pcLanIps = intent.getStringExtra("pc_lan_ip")
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() && !it.startsWith("127.") }
            .orEmpty()
        val autoConnect = intent.getBooleanExtra("auto_connect", false)

        // Consume the extra so rotating the phone doesn't re-trigger MediaProjection prompt
        intent.removeExtra("usb_token")

        val usbPc = DiscoveredPc(
            name = "$pcName (USB)",
            host = "127.0.0.1",
            port = pcPort,
            authToken = usbToken,
        )
        prefs.savePairedPc(usbPc)
        for (ip in pcLanIps) {
            prefs.savePairedPc(
                DiscoveredPc(
                    name = pcName,
                    host = ip,
                    port = pcPort,
                    authToken = usbToken,
                ),
            )
        }
        pairedPcsState = prefs.loadPairedPcs()

        val curState = MirrorStateHolder.stats.value.state
        val isBusy = curState == ConnectionState.STREAMING ||
            curState == ConnectionState.CONNECTING ||
            curState == ConnectionState.RECONNECTING ||
            pendingTarget != null
        if (autoConnect && !isBusy) {
            beginMirroring(usbPc, usbToken)
        }
    }

    private fun beginMirroring(pc: DiscoveredPc, codeOrToken: String) {
        pendingTarget = pc to codeOrToken
        val neededPermissions = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (configState.captureAudio &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.RECORD_AUDIO,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.RECORD_AUDIO)
            }
        }

        if (neededPermissions.isNotEmpty()) {
            permissionLauncher.launch(neededPermissions.toTypedArray())
        } else {
            launchMediaProjectionPrompt()
        }
    }

    private fun launchMediaProjectionPrompt() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        projectionLauncher.launch(captureIntent)
    }
}
