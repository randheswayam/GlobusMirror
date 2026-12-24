// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 TAN GLOBUS AI

package com.randheswayam.airmirror.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.randheswayam.airmirror.MainActivity
import com.randheswayam.airmirror.R
import com.randheswayam.airmirror.data.MirrorPreferences
import com.randheswayam.airmirror.discovery.NsdDiscoveryManager
import com.randheswayam.airmirror.input.AirMirrorAccessibilityService
import com.randheswayam.airmirror.input.ShellInputClient
import com.randheswayam.airmirror.model.ConnectionState
import com.randheswayam.airmirror.model.DiscoveredPc
import com.randheswayam.airmirror.model.MirrorConfig
import com.randheswayam.airmirror.model.ResolutionPreset
import com.randheswayam.airmirror.model.VideoCodec
import com.randheswayam.airmirror.privacy.GameGuard
import com.randheswayam.airmirror.protocol.AirMirrorProtocol
import com.randheswayam.airmirror.streaming.AudioCaptureSender
import com.randheswayam.airmirror.streaming.MediaSender
import com.randheswayam.airmirror.streaming.TcpMediaSender
import com.randheswayam.airmirror.streaming.UdpMediaSender
import com.randheswayam.airmirror.streaming.VideoEncoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket

class MirrorForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var sessionJob: Job? = null
    private var statsJob: Job? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoEncoder: VideoEncoder? = null
    @Volatile
    private var videoSender: MediaSender? = null
    @Volatile
    private var audioSender: MediaSender? = null
    private var audioCaptureSender: AudioCaptureSender? = null

    // The single writer for the control socket. Every message (ping, config, stop) must go
    // through this same object: writeTcpMessage() synchronizes on it, so writes never interleave.
    @Volatile private var controlOut: DataOutputStream? = null

    // Current media transport, used to (re)open the audio stream when settings change live.
    @Volatile private var currentTargetHost: String? = null
    @Volatile private var currentUseUsb = false
    @Volatile private var currentVideoPort = AirMirrorProtocol.DEFAULT_VIDEO_PORT
    @Volatile private var currentAudioPort = AirMirrorProtocol.DEFAULT_AUDIO_PORT
    private var controlSocket: Socket? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var prefs: MirrorPreferences
    private var activeConfig: MirrorConfig? = null
    private var currentWidth: Int = 0
    private var currentHeight: Int = 0
    private var lastDisplayRotation: Int = -1
    private var displayListener: DisplayManager.DisplayListener? = null

    // Games-only privacy: while true the virtual display feeds nothing to the encoder,
    // audio is not sent and PC input is ignored.
    @Volatile private var privacyActive = false
    private var privacyJob: Job? = null
    @Volatile private var wifiHostsSnapshot: List<String> = emptyList()

    override fun onCreate() {
        super.onCreate()
        prefs = MirrorPreferences(this)
        GameGuard.init(this)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopMirroring()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_APPLY_CONFIG) {
            // Settings changed in the phone UI while streaming: apply them now.
            val cur = activeConfig
            if (cur != null) {
                val updated = prefs.loadConfig()
                serviceScope.launch { applyConfigLive(cur, updated) }
            }
            return START_NOT_STICKY
        }

        val pcHost = intent?.getStringExtra(EXTRA_PC_HOST) ?: return START_NOT_STICKY
        val pcName = intent.getStringExtra(EXTRA_PC_NAME) ?: pcHost
        val controlPort = intent.getIntExtra(EXTRA_PC_PORT, AirMirrorProtocol.DEFAULT_CONTROL_PORT)
        val pairingCodeOrToken = intent.getStringExtra(EXTRA_PAIRING_CODE) ?: ""
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            MirrorStateHolder.update {
                it.copy(state = ConnectionState.ERROR, errorMessage = "Screen capture permission denied")
            }
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification("Connecting to $pcName...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val config = prefs.loadConfig()
        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            MirrorStateHolder.update {
                it.copy(state = ConnectionState.ERROR, errorMessage = "Failed to obtain MediaProjection")
            }
            stopSelf()
            return START_NOT_STICKY
        }

        mediaProjection = projection
        projection.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.i(TAG, "MediaProjection stopped by system")
                    stopMirroring()
                }

                // Android 14+: called when the captured content is hidden, e.g. when only one app
                // was shared and the user switched to another app. The PC would show black.
                override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                    Log.i(TAG, "Captured content visible: $isVisible")
                    MirrorStateHolder.update {
                        it.copy(
                            errorMessage = if (isVisible) null else
                                "Screen capture is hidden (only one app was shared). Stop and start mirroring again " +
                                    "and choose \"Entire screen\" to mirror every game.",
                        )
                    }
                }
            },
            mainHandler,
        )

        acquireWakeLock()
        startStreamingSession(pcName, pcHost, controlPort, pairingCodeOrToken, config)
        return START_NOT_STICKY
    }

    private fun startStreamingSession(
        pcName: String,
        pcHost: String,
        controlPort: Int,
        initialCodeOrToken: String,
        config: MirrorConfig,
    ) {
        sessionJob?.cancel()
        sessionJob = serviceScope.launch {
            var authToken = initialCodeOrToken
            var attempt = 0
            // All known Wi-Fi / Hotspot IPs for this PC (supports multi-NIC PCs + dynamic discovery).
            val wifiHosts = LinkedHashSet<String>()
            if (pcHost != USB_HOST) wifiHosts.add(pcHost)
            prefs.loadPairedPcs()
                .filter { it.host != USB_HOST && (authToken.isNotBlank() && it.authToken == authToken) }
                .forEach { wifiHosts.add(it.host) }
            var encodersStarted = false

            while (isActive) {
                try {
                    val curCfg = activeConfig ?: config
                    val cleanName = pcName.removeSuffix(" (USB)").trim().ifBlank { "PC" }
                    MirrorStateHolder.update {
                        it.copy(
                            state = if (attempt == 0) ConnectionState.CONNECTING else ConnectionState.RECONNECTING,
                            pcName = cleanName,
                            reconnectAttempt = attempt,
                            errorMessage = null,
                        )
                    }
                    updateNotification(
                        if (attempt == 0) "Connecting to $cleanName..."
                        else "Switching / Reconnecting to $cleanName...",
                    )

                    val useUsb = isUsbTunnelReachable(controlPort)
                    val (socket, targetHost) = openControlConnection(useUsb, wifiHosts, pcHost, controlPort)
                    val modeLabel = if (useUsb) "$cleanName (USB)" else "$cleanName (Wi-Fi)"
                    controlSocket = socket

                    val out = DataOutputStream(socket.getOutputStream())
                    controlOut = out
                    val input = DataInputStream(socket.getInputStream())

                    val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
                    val pairReq = AirMirrorProtocol.buildPairRequest(authToken, deviceName)
                    AirMirrorProtocol.writeTcpMessage(out, AirMirrorProtocol.MSG_PAIR_REQUEST, pairReq)

                    val (respType, respPayload) = AirMirrorProtocol.readTcpMessage(input)
                    if (respType != AirMirrorProtocol.MSG_PAIR_RESPONSE) {
                        throw IllegalStateException("Unexpected handshake message: $respType")
                    }
                    val pairResp = AirMirrorProtocol.parsePairResponse(respPayload)
                    if (pairResp.status != AirMirrorProtocol.PAIR_OK) {
                        MirrorStateHolder.update {
                            it.copy(
                                state = ConnectionState.PAIRING_REQUIRED,
                                errorMessage = "Invalid or expired pairing code. Check the code on your PC.",
                            )
                        }
                        stopMirroring()
                        return@launch
                    }

                    authToken = pairResp.token
                    pairResp.pcLanIp
                        ?.split(",")
                        ?.map { it.trim() }
                        ?.filter { it.isNotBlank() && it != USB_HOST }
                        ?.forEach { ip ->
                            wifiHosts.add(ip)
                            prefs.savePairedPc(
                                DiscoveredPc(
                                    name = cleanName,
                                    host = ip,
                                    port = controlPort,
                                    authToken = authToken,
                                ),
                            )
                        }
                    if (!useUsb && targetHost != USB_HOST) {
                        // Promote the working Wi-Fi IP to first priority
                        val ordered = listOf(targetHost) + wifiHosts.filterNot { it == targetHost }
                        wifiHosts.clear()
                        wifiHosts.addAll(ordered)
                    }
                    prefs.savePairedPc(
                        DiscoveredPc(
                            name = if (targetHost == USB_HOST) "$cleanName (USB)" else cleanName,
                            host = targetHost,
                            port = controlPort,
                            authToken = authToken,
                        ),
                    )

                    val (targetW, targetH, densityDpi, targetFps) = computeStreamGeometry(curCfg)
                    val streamCfg = AirMirrorProtocol.buildStreamConfig(
                        width = targetW,
                        height = targetH,
                        fps = targetFps,
                        codecId = curCfg.codec.protocolId,
                        bitrateBps = curCfg.bitrateMbps * 1_000_000,
                        audioEnabled = curCfg.captureAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
                        sampleRate = AudioCaptureSender.SAMPLE_RATE,
                        channels = AudioCaptureSender.CHANNELS,
                    )
                    AirMirrorProtocol.writeTcpMessage(out, AirMirrorProtocol.MSG_STREAM_CONFIG, streamCfg)
                    wifiHostsSnapshot = wifiHosts.toList()

                    if (!encodersStarted) {
                        val initialGuard = GameGuard.state.value
                        privacyActive = initialGuard.isPrivate
                        MirrorStateHolder.update {
                            it.copy(
                                privacyPaused = initialGuard.isPrivate,
                                pausedAppLabel = if (initialGuard.isPrivate) initialGuard.foregroundLabel else null,
                                pausedAppPackage = if (initialGuard.isPrivate) initialGuard.foregroundPackage else null,
                            )
                        }
                        startMediaPipeline(
                            targetHost = targetHost,
                            useUsb = useUsb,
                            videoPort = pairResp.videoPort,
                            audioPort = pairResp.audioPort,
                            width = targetW,
                            height = targetH,
                            targetFps = targetFps,
                            densityDpi = densityDpi,
                            config = curCfg,
                        )
                        encodersStarted = true
                    } else {
                        switchMediaTransport(
                            targetHost = targetHost,
                            useUsb = useUsb,
                            videoPort = pairResp.videoPort,
                            audioPort = pairResp.audioPort,
                            audioEnabled = curCfg.captureAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
                        )
                        videoEncoder?.requestKeyFrame()
                    }

                    // Tell this (new) connection whether we're outside a game right now.
                    AirMirrorProtocol.writeTcpMessage(
                        out,
                        AirMirrorProtocol.MSG_PRIVACY,
                        AirMirrorProtocol.buildPrivacyPayload(privacyActive),
                    )

                    attempt = 0
                    MirrorStateHolder.update {
                        it.copy(
                            state = ConnectionState.STREAMING,
                            pcName = modeLabel,
                            pcHost = targetHost,
                            reconnectAttempt = 0,
                            errorMessage = null,
                            transport = if (useUsb) "USB" else "Wi-Fi",
                            wifiBackupReady = if (useUsb) it.wifiBackupReady else null,
                        )
                    }
                    updateNotification("Mirroring to $modeLabel (${curCfg.resolution.shortEdge}p$targetFps)")

                    runHeartbeatLoop(socket, out, input, targetHost, controlPort, useUsb)
                } catch (e: Exception) {
                    if (!isActive) break
                    Log.w(TAG, "Control connection lost: ${e.message}", e)
                    MirrorStateHolder.update {
                        it.copy(errorMessage = "Retrying: ${e.javaClass.simpleName}: ${e.message}")
                    }
                    closeControlSocket()
                    ShellInputClient.close()
                    attempt++
                    // Retry fast: 0.3 s, 0.6 s, 1.2 s, then every 2 s.
                    val backoffMs = minOf(300L * (1L shl minOf(attempt - 1, 3)), 2_000L)
                    delay(backoffMs)
                }
            }
        }
    }

    /**
     * Connects to 127.0.0.1 when USB tunnel is active; when USB is unplugged, tries every known
     * PC LAN/Hotspot IP first and falls back to live offline UDP broadcast discovery automatically.
     */
    private fun openControlConnection(
        useUsb: Boolean,
        wifiHosts: LinkedHashSet<String>,
        fallbackHost: String,
        controlPort: Int,
    ): Pair<Socket, String> {
        if (useUsb) {
            val s = Socket().apply {
                tcpNoDelay = true
                soTimeout = USB_READ_TIMEOUT_MS
                connect(InetSocketAddress(USB_HOST, controlPort), 800)
            }
            return s to USB_HOST
        }

        fun tryConnect(host: String, timeoutMs: Int): Socket? {
            if (host.isBlank() || host == USB_HOST) return null
            val s = Socket()
            return try {
                s.tcpNoDelay = true
                s.soTimeout = WIFI_READ_TIMEOUT_MS
                s.connect(InetSocketAddress(host, controlPort), timeoutMs)
                s
            } catch (_: Exception) {
                runCatching { s.close() }
                null
            }
        }

        for (candidate in wifiHosts.toList()) {
            tryConnect(candidate, 900)?.let { return it to candidate }
        }

        // Actively broadcast on local Wi-Fi / Hotspot / USB-tether subnets to discover PC's live IP
        for (discovered in NsdDiscoveryManager.discoverPcsOnceOffline(controlPort, timeoutMs = 350)) {
            wifiHosts.add(discovered.host)
            tryConnect(discovered.host, 900)?.let { return it to discovered.host }
        }

        if (fallbackHost != USB_HOST) {
            tryConnect(fallbackHost, CONNECT_TIMEOUT_MS)?.let { return it to fallbackHost }
        }
        throw IllegalStateException("Wi-Fi host unreachable — ensure phone and PC share Wi-Fi or Hotspot")
    }

    private fun isUsbTunnelReachable(controlPort: Int): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", controlPort), 200)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun buildMediaSender(host: String, port: Int, streamType: Byte, useUsb: Boolean): MediaSender {
        return if (useUsb) {
            TcpMediaSender(host, port, streamType)
        } else {
            UdpMediaSender(host, port, streamType)
        }.apply { start() }
    }

    private fun switchMediaTransport(
        targetHost: String,
        useUsb: Boolean,
        videoPort: Int,
        audioPort: Int,
        audioEnabled: Boolean,
    ) {
        val oldV = videoSender
        val oldA = audioSender
        rememberTransport(targetHost, useUsb, videoPort, audioPort)
        val newV = buildMediaSender(targetHost, videoPort, AirMirrorProtocol.STREAM_VIDEO, useUsb)
        videoSender = newV
        oldV?.stop()

        if (audioEnabled) {
            val aPort = if (useUsb) videoPort else audioPort
            val newA = buildMediaSender(targetHost, aPort, AirMirrorProtocol.STREAM_AUDIO, useUsb)
            audioSender = newA
            oldA?.stop()
        }
    }

    private fun startMediaPipeline(
        targetHost: String,
        useUsb: Boolean,
        videoPort: Int,
        audioPort: Int,
        width: Int,
        height: Int,
        targetFps: Int,
        densityDpi: Int,
        config: MirrorConfig,
    ) {
        activeConfig = config
        currentWidth = width
        currentHeight = height
        Log.i(TAG, "Starting capture ${width}x$height @ ${targetFps}fps, dpi=$densityDpi, usb=$useUsb")
        rememberTransport(targetHost, useUsb, videoPort, audioPort)

        val vSender = buildMediaSender(targetHost, videoPort, AirMirrorProtocol.STREAM_VIDEO, useUsb)
        videoSender = vSender

        val encoder = createAndStartEncoder(width, height, targetFps, config)
        videoEncoder = encoder

        val projection = mediaProjection ?: throw IllegalStateException("MediaProjection is null")
        virtualDisplay = projection.createVirtualDisplay(
            "GlobusMirror-Display",
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            if (privacyActive) null else encoder.inputSurface,
            null,
            mainHandler,
        )

        registerOrientationListener()
        startPrivacyWatcher()

        if (config.captureAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val aPort = if (useUsb) videoPort else audioPort
                val aSender = buildMediaSender(targetHost, aPort, AirMirrorProtocol.STREAM_AUDIO, useUsb)
                audioSender = aSender
                audioCaptureSender = AudioCaptureSender(projection) { audioSender }.apply {
                    muted = privacyActive
                    start()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Audio capture unavailable: ${e.message}")
            }
        }

        startStatsLoop()
    }

    private suspend fun runHeartbeatLoop(
        socket: Socket,
        out: DataOutputStream,
        input: DataInputStream,
        pcHost: String,
        controlPort: Int,
        isUsb: Boolean,
    ) {
        val pingJob = serviceScope.launch {
            var tick = 0
            while (isActive && !socket.isClosed) {
                try {
                    val sentAt = SystemClock.elapsedRealtime()
                    AirMirrorProtocol.writeTcpMessage(
                        out,
                        AirMirrorProtocol.MSG_HEARTBEAT_PING,
                        AirMirrorProtocol.buildHeartbeatPayload(
                            sentAt,
                            System.nanoTime() / 1000L, // same clock as MediaCodec frame timestamps
                            MirrorStateHolder.stats.value.latencyMs,
                        ),
                    )
                    tick++
                    // Check for a newly plugged USB cable about once a second.
                    if (!isUsb && tick % 2 == 0 && isUsbTunnelReachable(controlPort)) {
                        Log.i(TAG, "USB cable detected, switching seamlessly to USB transport")
                        closeControlSocket()
                        ShellInputClient.close()
                        break
                    }
                    // On USB, check every ~5 s that the PC is also reachable over Wi-Fi, so the
                    // app can tell the player whether unplugging will keep the stream going.
                    if (isUsb && tick % 10 == 1) {
                        // Separate coroutine: a slow probe must never delay the pings.
                        serviceScope.launch {
                            val ready = isAnyWifiHostReachable(controlPort)
                            MirrorStateHolder.update {
                                if (it.state == ConnectionState.STREAMING && it.transport == "USB") {
                                    it.copy(wifiBackupReady = ready)
                                } else {
                                    it
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    // A ping could not be written: the cable was pulled or Wi-Fi dropped. Close
                    // now so the read loop fails immediately and we switch transport at once
                    // instead of waiting for the read timeout.
                    closeControlSocket()
                    ShellInputClient.close()
                    break
                }
                delay(HEARTBEAT_INTERVAL_MS)
            }
        }

        try {
            while (serviceScope.isActive && !socket.isClosed) {
                val (msgType, payload) = AirMirrorProtocol.readTcpMessage(input)
                when (msgType) {
                    AirMirrorProtocol.MSG_HEARTBEAT_PONG -> {
                        val echoed = AirMirrorProtocol.parseHeartbeatPayload(payload)
                        val rtt = (SystemClock.elapsedRealtime() - echoed).toInt().coerceAtLeast(0)
                        MirrorStateHolder.update { it.copy(latencyMs = rtt) }
                    }
                    AirMirrorProtocol.MSG_INPUT_EVENT -> {
                        val raw = AirMirrorProtocol.parseInputEvent(payload)
                        val mapped = mapToScreen(raw.normX, raw.normY)
                        // A new touch outside the picture of an upright app (the black sides) is ignored.
                        if (mapped == null && raw.action != AirMirrorProtocol.INPUT_ACTION_UP &&
                            raw.action != AirMirrorProtocol.INPUT_ACTION_MOVE) continue
                        val evt = raw.copy(
                            normX = mapped?.first ?: raw.normX.coerceIn(0f, 1f),
                            normY = mapped?.second ?: raw.normY.coerceIn(0f, 1f),
                        )
                        // Never let the PC touch a non-game app (lifting a finger is still fine).
                        if (privacyActive && evt.action != AirMirrorProtocol.INPUT_ACTION_UP) continue
                        // Prefer scrcpy-grade ShellInputServer (multi-touch MotionEvent, works in BGMI
                        // without Accessibility); fall back to Accessibility gesture service.
                        val handledByShell = ShellInputClient.dispatch(
                            action = evt.action,
                            pointerId = evt.pointerId,
                            normX = evt.normX,
                            normY = evt.normY,
                        )
                        if (!handledByShell) {
                            val a11y = AirMirrorAccessibilityService.instance
                            if (a11y == null) {
                                // Nothing can perform the touch: tell the player instead of
                                // silently dropping keyboard / mouse / controller input.
                                if (MirrorStateHolder.stats.value.inputProblem == null) {
                                    Log.w(TAG, "PC input received but no touch method: Accessibility off and no USB touch server")
                                    MirrorStateHolder.update {
                                        it.copy(
                                            inputProblem = "Your PC's keyboard, mouse or controller can't reach the game. " +
                                                "Turn on GlobusMirror in Accessibility (vivo turns it off after every " +
                                                "update), or plug in the USB cable once.",
                                        )
                                    }
                                }
                            } else {
                                a11y.dispatchTouch(
                                    action = evt.action,
                                    pointerId = evt.pointerId,
                                    normX = evt.normX,
                                    normY = evt.normY,
                                )
                                if (MirrorStateHolder.stats.value.inputProblem != null) {
                                    MirrorStateHolder.update { it.copy(inputProblem = null) }
                                }
                            }
                        } else if (MirrorStateHolder.stats.value.inputProblem != null) {
                            MirrorStateHolder.update { it.copy(inputProblem = null) }
                        }
                    }
                    AirMirrorProtocol.MSG_REMOTE_SETTINGS -> {
                        val remote = AirMirrorProtocol.parseRemoteSettings(payload)
                        val cur = activeConfig ?: continue
                        val res = ResolutionPreset.entries.getOrElse(remote.resolutionIdx) { cur.resolution }
                        applyConfigLive(
                            cur,
                            cur.copy(
                                resolution = res,
                                fps = remote.fps,
                                bitrateMbps = remote.bitrateMbps,
                                captureAudio = remote.audioEnabled,
                            ),
                        )
                    }
                    AirMirrorProtocol.MSG_SHELL_INPUT_TOKEN -> {
                        // Secret for the PC-started touch server (see ShellInputServer).
                        ShellInputClient.setToken(String(payload, Charsets.UTF_8))
                    }
                    AirMirrorProtocol.MSG_REQUEST_KEYFRAME -> {
                        // PC lost a frame: send an IDR now so the picture recovers instantly.
                        videoEncoder?.requestKeyFrame()
                    }
                    AirMirrorProtocol.MSG_STOP_STREAM -> {
                        Log.i(TAG, "PC requested stop stream")
                        stopMirroring()
                        return
                    }
                }
            }
        } finally {
            pingJob.cancel()
        }
    }

    private fun startStatsLoop() {
        statsJob?.cancel()
        statsJob = serviceScope.launch {
            while (isActive) {
                delay(1000L)
                val fps = videoEncoder?.consumeEncodedFps() ?: 0
                val videoBytes = videoSender?.consumeBytesSent() ?: 0L
                val audioBytes = audioSender?.consumeBytesSent() ?: 0L
                val bitrateKbps = (((videoBytes + audioBytes) * 8L) / 1000L).toInt()
                val dropped = videoEncoder?.getDroppedFrames() ?: 0
                MirrorStateHolder.update {
                    it.copy(
                        fps = fps,
                        bitrateKbps = bitrateKbps,
                        droppedFrames = dropped,
                    )
                }
            }
        }
    }

    private fun resolveTargetFps(configuredFps: Int): Int {
        if (configuredFps > 0) return configuredFps
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val refresh = dm.getDisplay(Display.DEFAULT_DISPLAY)?.refreshRate ?: 60f
        return refresh.toInt().coerceIn(30, 120)
    }

    private fun createAndStartEncoder(
        width: Int,
        height: Int,
        fps: Int,
        config: MirrorConfig,
    ): VideoEncoder {
        return VideoEncoder(
            width = width,
            height = height,
            fps = fps,
            bitrateBps = config.bitrateMbps * 1_000_000,
            codec = config.codec,
            onEncodedFrame = { data, ptsUs, isKey ->
                try {
                    videoSender?.sendFrame(data, ptsUs, isKey)
                } catch (e: Exception) {
                    Log.w(TAG, "Media send error: ${e.message}")
                }
            },
            onError = { err ->
                Log.e(TAG, "VideoEncoder fatal error", err)
                MirrorStateHolder.update {
                    it.copy(state = ConnectionState.ERROR, errorMessage = "Encoder error: ${err.message}")
                }
                stopMirroring()
            },
        ).apply { start() }
    }

    private fun registerOrientationListener() {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        lastDisplayRotation = dm.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        if (displayListener != null) return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY) return
                // Ignore LTPO variable-refresh-rate / brightness events; only react to actual rotation
                val rot = dm.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: return
                if (rot == lastDisplayRotation) return
                lastDisplayRotation = rot
                // The capture is always landscape (see computeCaptureDimensions), so nothing is
                // resized when the screen turns: Android fits the new orientation into the same
                // picture. Resizing on rotation squashed the picture on some ROMs (vivo OriginOS).
                Log.i(TAG, "Display rotation -> $rot (capture stays ${currentWidth}x$currentHeight)")
            }
        }
        displayListener = listener
        dm.registerDisplayListener(listener, mainHandler)
    }

    private fun rememberTransport(host: String, useUsb: Boolean, videoPort: Int, audioPort: Int) {
        currentTargetHost = host
        currentUseUsb = useUsb
        currentVideoPort = videoPort
        currentAudioPort = audioPort
    }

    /**
     * Applies new settings while streaming: resolution, fps, bitrate, codec and audio.
     * Used by the phone UI (ACTION_APPLY_CONFIG) and by the PC side menu (MSG_REMOTE_SETTINGS).
     */
    private fun applyConfigLive(cur: MirrorConfig, updated: MirrorConfig) {
        activeConfig = updated
        prefs.saveConfig(updated)
        if (updated.captureAudio != cur.captureAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (updated.captureAudio) {
                val proj = mediaProjection
                val host = currentTargetHost
                if (proj != null && host != null && audioCaptureSender == null) {
                    try {
                        val aPort = if (currentUseUsb) currentVideoPort else currentAudioPort
                        audioSender = buildMediaSender(host, aPort, AirMirrorProtocol.STREAM_AUDIO, currentUseUsb)
                        audioCaptureSender = AudioCaptureSender(proj) { audioSender }.apply {
                            muted = privacyActive
                            start()
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Live audio enable failed: ${e.message}")
                    }
                }
            } else {
                audioCaptureSender?.stop()
                audioCaptureSender = null
                audioSender?.stop()
                audioSender = null
            }
        }
        val videoChanged = updated.resolution != cur.resolution || updated.fps != cur.fps ||
            updated.bitrateMbps != cur.bitrateMbps || updated.codec != cur.codec
        if (videoChanged) reconfigureVideoPipeline(updated, forceRestart = true)
    }

    private fun reconfigureVideoPipeline(cfg: MirrorConfig, forceRestart: Boolean) {
        val (newW, newH, densityDpi, fittedFps) = computeStreamGeometry(cfg)
        if (!forceRestart && newW == currentWidth && newH == currentHeight) return
        val vd = virtualDisplay ?: return

        val rot = (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY)?.rotation
        Log.i(TAG, "Reconfiguring video: ${currentWidth}x$currentHeight -> ${newW}x$newH @ ${cfg.fps}fps (${cfg.bitrateMbps}Mbps), display rotation=$rot")
        currentWidth = newW
        currentHeight = newH
        serviceScope.launch {
            try {
                val targetFps = fittedFps
                val oldEncoder = videoEncoder
                val newEncoder = createAndStartEncoder(newW, newH, targetFps, cfg)
                videoEncoder = newEncoder
                // Detach, resize, re-attach: some ROMs (e.g. vivo OriginOS) keep the old portrait
                // layout if the display is resized while a surface is attached, which squashes a
                // landscape game into a thin strip on the PC.
                vd.surface = null
                vd.resize(newW, newH, densityDpi)
                vd.surface = if (privacyActive) null else newEncoder.inputSurface
                newEncoder.requestKeyFrame()
                oldEncoder?.stop()

                controlOut?.let { out ->
                    if (controlSocket?.isClosed == false) {
                        val streamCfg = AirMirrorProtocol.buildStreamConfig(
                            width = newW,
                            height = newH,
                            fps = targetFps,
                            codecId = cfg.codec.protocolId,
                            bitrateBps = cfg.bitrateMbps * 1_000_000,
                            audioEnabled = cfg.captureAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
                            sampleRate = AudioCaptureSender.SAMPLE_RATE,
                            channels = AudioCaptureSender.CHANNELS,
                        )
                        AirMirrorProtocol.writeTcpMessage(out, AirMirrorProtocol.MSG_STREAM_CONFIG, streamCfg)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Video reconfigure failed: ${e.message}")
            }
        }
    }

    private data class StreamGeometry(val width: Int, val height: Int, val densityDpi: Int, val fps: Int)

    /** Capture size + fps clamped to the screen's native resolution and the hardware encoder's limits. */
    private fun computeStreamGeometry(cfg: MirrorConfig): StreamGeometry {
        val (w, h, dpi) = computeCaptureDimensions(cfg.resolution)
        val (fw, fh, ffps) = VideoEncoder.fitToEncoder(cfg.codec.mimeType, w, h, resolveTargetFps(cfg.fps))
        return StreamGeometry(fw, fh, dpi, ffps)
    }

    private fun computeCaptureDimensions(preset: ResolutionPreset): Triple<Int, Int, Int> {
        val dm = resources.displayMetrics
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val displayMgr = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val rotation = displayMgr.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0

        val (boundsW, boundsH) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            dm.widthPixels to dm.heightPixels
        }

        val longPx = maxOf(boundsW, boundsH)
        val shortPx = minOf(boundsW, boundsH)
        // Games are landscape, so the capture is always landscape. Upright screens appear centred
        // with black sides, and PC touches are mapped back by mapToScreen().
        val isLandscape = true
        val aspect = if (shortPx > 0) longPx.toDouble() / shortPx.toDouble() else 16.0 / 9.0
        // scrcpy-style dimension bounding: honor preset shortEdge up to 4K UHD (max 3840 long edge)
        // so 20:9 displays hit true 3840x1728 on 2160p instead of overflowing 4K hardware encoders.
        var targetShort = preset.shortEdge
        var targetLong = (targetShort * aspect).toInt()
        if (targetLong > 3840) {
            targetLong = 3840
            targetShort = (targetLong / aspect).toInt()
        }
        val rawW = if (isLandscape) targetLong else targetShort
        val rawH = if (isLandscape) targetShort else targetLong
        // Align to 16px boundaries for hardware MediaCodec compatibility
        val alignedW = ((rawW + 8) / 16) * 16
        val alignedH = ((rawH + 8) / 16) * 16
        return Triple(alignedW.coerceAtLeast(320), alignedH.coerceAtLeast(320), dm.densityDpi)
    }

    /**
     * PC touches arrive as positions in the (always landscape) captured picture. When the phone
     * screen is upright, Android shows it centred in that picture with black sides, so convert
     * to a position on the real screen. Returns null for a point in the black sides.
     */
    private fun mapToScreen(normX: Float, normY: Float): Pair<Float, Float>? {
        val capW = currentWidth
        val capH = currentHeight
        if (capW <= 0 || capH <= 0) return normX to normY
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return normX to normY
        val real = android.graphics.Point()
        @Suppress("DEPRECATION")
        display.getRealSize(real)
        val rot = display.rotation
        val longSide = maxOf(real.x, real.y).toFloat()
        val shortSide = minOf(real.x, real.y).toFloat()
        val screenW = if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) longSide else shortSide
        val screenH = if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) shortSide else longSide
        val capAspect = capW.toFloat() / capH
        val screenAspect = screenW / screenH
        return if (screenAspect < capAspect - 0.02f) {
            // Upright screen: fills the picture's height, centred horizontally.
            val contentW = screenAspect / capAspect
            val x = (normX - (1f - contentW) / 2f) / contentW
            if (x < 0f || x > 1f) null else x to normY
        } else if (screenAspect > capAspect + 0.02f) {
            // Wider than the picture: fills its width, centred vertically.
            val contentH = capAspect / screenAspect
            val y = (normY - (1f - contentH) / 2f) / contentH
            if (y < 0f || y > 1f) null else normX to y
        } else {
            normX to normY
        }
    }

    /** Watches the foreground app and pauses / resumes the stream for games-only privacy. */
    private fun startPrivacyWatcher() {
        privacyJob?.cancel()
        privacyJob = serviceScope.launch {
            GameGuard.state
                .map { Triple(it.isPrivate, it.foregroundLabel, it.foregroundPackage) }
                .distinctUntilChanged()
                .collect { (isPrivate, label, pkg) ->
                    MirrorStateHolder.update {
                        it.copy(
                            privacyPaused = isPrivate,
                            pausedAppLabel = if (isPrivate) label else null,
                            pausedAppPackage = if (isPrivate) pkg else null,
                        )
                    }
                    if (isPrivate != privacyActive) applyPrivacy(isPrivate)
                }
        }
    }

    private fun applyPrivacy(isPrivate: Boolean) {
        privacyActive = isPrivate
        Log.i(TAG, if (isPrivate) "Privacy: non-game app in front, pausing stream" else "Privacy: game in front, resuming")
        mainHandler.post {
            // Detaching the surface means the encoder gets no new pictures at all.
            val attach = !privacyActive
            runCatching { virtualDisplay?.surface = if (attach) videoEncoder?.inputSurface else null }
            if (attach) videoEncoder?.requestKeyFrame()
        }
        audioCaptureSender?.muted = isPrivate
        controlOut?.let { out ->
            runCatching {
                AirMirrorProtocol.writeTcpMessage(
                    out,
                    AirMirrorProtocol.MSG_PRIVACY,
                    AirMirrorProtocol.buildPrivacyPayload(isPrivate),
                )
            }
        }
        updateNotification(if (isPrivate) "Paused for privacy: open a game to resume" else "Mirroring your game")
    }

    private fun isAnyWifiHostReachable(controlPort: Int): Boolean {
        for (host in wifiHostsSnapshot) {
            if (host == USB_HOST) continue
            val ok = try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, controlPort), 400)
                    true
                }
            } catch (_: Exception) {
                false
            }
            if (ok) return true
        }
        return false
    }

    private fun closeControlSocket() {
        try {
            controlSocket?.close()
        } catch (_: Exception) {
        } finally {
            controlSocket = null
            controlOut = null
        }
    }

    fun stopMirroring() {
        sessionJob?.cancel()
        statsJob?.cancel()
        privacyJob?.cancel()
        privacyActive = false
        try {
            controlOut?.let { out ->
                if (controlSocket?.isClosed == false) {
                    AirMirrorProtocol.writeTcpMessage(out, AirMirrorProtocol.MSG_STOP_STREAM, ByteArray(0))
                }
            }
        } catch (_: Exception) {
        }
        closeControlSocket()
        ShellInputClient.close()
        displayListener?.let { listener ->
            (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(listener)
        }
        displayListener = null
        audioCaptureSender?.stop()
        audioCaptureSender = null
        audioSender?.stop()
        audioSender = null
        virtualDisplay?.release()
        virtualDisplay = null
        videoEncoder?.stop()
        videoEncoder = null
        videoSender?.stop()
        videoSender = null
        mediaProjection?.stop()
        mediaProjection = null
        releaseWakeLock()
        MirrorStateHolder.reset()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    @Suppress("DEPRECATION")
    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GlobusMirror::StreamWakeLock").apply {
                acquire(4 * 60 * 60 * 1000L)
            }
        }
        if (wifiLock == null) {
            runCatching {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "GlobusMirror::LowLatencyWifi").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "GlobusMirror Streaming",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Keeps wireless screen mirroring active during gameplay"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MirrorForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("GlobusMirror Active")
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "MirrorForegroundSvc"
        private const val USB_HOST = "127.0.0.1"
        private const val HEARTBEAT_INTERVAL_MS = 500L
        private const val USB_READ_TIMEOUT_MS = 1_500
        private const val WIFI_READ_TIMEOUT_MS = 5_500
        private const val CONNECT_TIMEOUT_MS = 1_500
        private const val CHANNEL_ID = "airmirror_stream"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.randheswayam.airmirror.START"
        const val ACTION_STOP = "com.randheswayam.airmirror.STOP"
        const val ACTION_APPLY_CONFIG = "com.randheswayam.airmirror.APPLY_CONFIG"

        const val EXTRA_PC_NAME = "pc_name"
        const val EXTRA_PC_HOST = "pc_host"
        const val EXTRA_PC_PORT = "pc_port"
        const val EXTRA_PAIRING_CODE = "pairing_code"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
    }
}
