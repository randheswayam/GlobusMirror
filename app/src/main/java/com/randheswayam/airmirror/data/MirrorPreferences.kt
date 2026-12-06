// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 TAN GLOBUS AI

package com.randheswayam.airmirror.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.randheswayam.airmirror.model.DiscoveredPc
import com.randheswayam.airmirror.model.MirrorConfig
import com.randheswayam.airmirror.model.QualityPreset
import com.randheswayam.airmirror.model.ResolutionPreset
import com.randheswayam.airmirror.model.VideoCodec
import org.json.JSONArray
import org.json.JSONObject

class MirrorPreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("airmirror_prefs", Context.MODE_PRIVATE)

    fun loadConfig(): MirrorConfig {
        val qualityName = prefs.getString(KEY_QUALITY_PRESET, QualityPreset.HD.name)
        val quality = runCatching { QualityPreset.valueOf(qualityName ?: "") }
            .getOrDefault(QualityPreset.HD)
        val resName = prefs.getString(KEY_RESOLUTION, ResolutionPreset.P1080.name)
        val resolution = runCatching { ResolutionPreset.valueOf(resName ?: "") }
            .getOrDefault(ResolutionPreset.P1080)
        val codecName = prefs.getString(KEY_CODEC, VideoCodec.H264.name)
        val codec = runCatching { VideoCodec.valueOf(codecName ?: "") }
            .getOrDefault(VideoCodec.H264)
        return MirrorConfig(
            qualityPreset = quality,
            resolution = resolution,
            fps = prefs.getInt(KEY_FPS, 0),
            bitrateMbps = prefs.getInt(KEY_BITRATE_MBPS, 10),
            codec = codec,
            captureAudio = prefs.getBoolean(KEY_CAPTURE_AUDIO, Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q),
            controlPort = prefs.getInt(KEY_CONTROL_PORT, 27183),
        )
    }

    fun saveConfig(config: MirrorConfig) {
        prefs.edit()
            .putString(KEY_QUALITY_PRESET, config.qualityPreset.name)
            .putString(KEY_RESOLUTION, config.resolution.name)
            .putInt(KEY_FPS, config.fps)
            .putInt(KEY_BITRATE_MBPS, config.bitrateMbps)
            .putString(KEY_CODEC, config.codec.name)
            .putBoolean(KEY_CAPTURE_AUDIO, config.captureAudio)
            .putInt(KEY_CONTROL_PORT, config.controlPort)
            .apply()
    }

    fun loadPairedPcs(): List<DiscoveredPc> {
        val raw = prefs.getString(KEY_PAIRED_PCS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { idx ->
                val obj = arr.getJSONObject(idx)
                DiscoveredPc(
                    name = obj.getString("name"),
                    host = obj.getString("host"),
                    port = obj.optInt("port", 27183),
                    authToken = obj.optString("authToken", "").ifBlank { null },
                )
            }
        }.getOrDefault(emptyList())
    }

    fun savePairedPc(pc: DiscoveredPc) {
        val current = loadPairedPcs().filterNot { it.host == pc.host }
        val updated = listOf(pc) + current
        val arr = JSONArray()
        updated.take(10).forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("name", item.name)
                    put("host", item.host)
                    put("port", item.port)
                    put("authToken", item.authToken ?: "")
                },
            )
        }
        prefs.edit().putString(KEY_PAIRED_PCS, arr.toString()).apply()
    }

    fun removePairedPc(host: String) {
        val updated = loadPairedPcs().filterNot { it.host == host }
        val arr = JSONArray()
        updated.forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("name", item.name)
                    put("host", item.host)
                    put("port", item.port)
                    put("authToken", item.authToken ?: "")
                },
            )
        }
        prefs.edit().putString(KEY_PAIRED_PCS, arr.toString()).apply()
    }

    companion object {
        private const val KEY_QUALITY_PRESET = "quality_preset"
        private const val KEY_RESOLUTION = "resolution"
        private const val KEY_FPS = "fps"
        private const val KEY_BITRATE_MBPS = "bitrate_mbps"
        private const val KEY_CODEC = "codec"
        private const val KEY_CAPTURE_AUDIO = "capture_audio"
        private const val KEY_CONTROL_PORT = "control_port"
        private const val KEY_PAIRED_PCS = "paired_pcs"
    }
}
