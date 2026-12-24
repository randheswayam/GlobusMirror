// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 TAN GLOBUS AI

package com.randheswayam.airmirror.model

enum class ResolutionPreset(val label: String, val longEdge: Int, val shortEdge: Int) {
    P720("720p", 1280, 720),
    P1080("1080p", 1920, 1080),
    P1440("1440p", 2560, 1440),
    P2160("2160p (4K)", 3840, 2160),
}

enum class QualityPreset(
    val label: String,
    val resolution: ResolutionPreset,
    val fps: Int,
    val bitrateMbps: Int,
) {
    PERFORMANCE("Performance", ResolutionPreset.P720, 60, 6),
    HD("HD", ResolutionPreset.P1080, 60, 10),
    FHD("FHD+", ResolutionPreset.P1440, 60, 16),
    CUSTOM("Custom", ResolutionPreset.P1080, 60, 8),
}

enum class VideoCodec(val label: String, val mimeType: String, val protocolId: Byte) {
    H264("H.264 (AVC)", "video/avc", 0),
    H265("H.265 (HEVC)", "video/hevc", 1),
}

data class MirrorConfig(
    val qualityPreset: QualityPreset = QualityPreset.HD,
    val resolution: ResolutionPreset = ResolutionPreset.P1080,
    // 0 = Auto (matches display refresh rate)
    val fps: Int = 0,
    val bitrateMbps: Int = 10,
    val codec: VideoCodec = VideoCodec.H264,
    val captureAudio: Boolean = true,
    val controlPort: Int = 27183,
)

data class DiscoveredPc(
    val name: String,
    val host: String,
    val port: Int = 27183,
    val authToken: String? = null,
) {
    val isPaired: Boolean get() = !authToken.isNullOrBlank()
}

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    PAIRING_REQUIRED,
    STREAMING,
    RECONNECTING,
    ERROR,
}

data class StreamStats(
    val state: ConnectionState = ConnectionState.DISCONNECTED,
    val pcName: String = "",
    val pcHost: String = "",
    val fps: Int = 0,
    val bitrateKbps: Int = 0,
    val latencyMs: Int = 0,
    val droppedFrames: Int = 0,
    val reconnectAttempt: Int = 0,
    val errorMessage: String? = null,
    /** "USB" or "Wi-Fi" while streaming. */
    val transport: String = "",
    /** While on USB: a Wi-Fi route to the PC exists, so unplugging keeps the stream going. */
    val wifiBackupReady: Boolean? = null,
    /** Games-only privacy: the stream is paused because a non-game app is in front. */
    val privacyPaused: Boolean = false,
    val pausedAppLabel: String? = null,
    val pausedAppPackage: String? = null,
    /** Set when the PC sends touches (keyboard, mouse, controller) but the phone can't perform them. */
    val inputProblem: String? = null,
)
