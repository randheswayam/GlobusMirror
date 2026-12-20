// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 TAN GLOBUS AI

package com.randheswayam.airmirror.streaming

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import java.util.concurrent.atomic.AtomicBoolean

@RequiresApi(Build.VERSION_CODES.Q)
class AudioCaptureSender(
    private val mediaProjection: MediaProjection,
    private val senderProvider: () -> MediaSender?,
) {
    private var audioRecord: AudioRecord? = null
    private val running = AtomicBoolean(false)
    private var captureThread: Thread? = null
    private var sendErrors = 0

    /** True while privacy mode is on: audio is captured but not sent. */
    @Volatile
    var muted: Boolean = false

    @SuppressLint("MissingPermission")
    fun start() {
        val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = maxOf(minBuf, CHUNK_BYTES * 4)

        val record = AudioRecord.Builder()
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(bufferSize)
            .setAudioPlaybackCaptureConfig(playbackConfig)
            .build()

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("AudioRecord failed to initialize for AudioPlaybackCapture")
        }

        audioRecord = record
        record.startRecording()
        running.set(true)

        captureThread = Thread(::captureLoop, "GlobusMirror-AudioCapture").apply {
            start()
        }
    }

    private fun captureLoop() {
        val record = audioRecord ?: return
        val buffer = ByteArray(CHUNK_BYTES)
        try {
            while (running.get()) {
                val read = record.read(buffer, 0, buffer.size)
                if (read > 0) {
                    // Privacy mode (a non-game app is in front): send nothing, so no other app's
                    // sound ever leaves the phone.
                    if (muted) continue
                    val payload = if (read == buffer.size) buffer.copyOf() else buffer.copyOf(read)
                    val ptsUs = SystemClock.elapsedRealtimeNanos() / 1000L
                    // A send can fail while USB is unplugged or the transport is being switched.
                    // Drop that chunk and keep capturing: the next sender takes over seamlessly.
                    try {
                        senderProvider()?.sendFrame(payload, ptsUs, isKeyFrame = true)
                    } catch (e: Exception) {
                        sendErrors++
                        if (sendErrors % 250 == 1) Log.w(TAG, "Audio send failed (transport switching?): ${e.message}")
                    }
                } else if (read < 0) {
                    Log.w(TAG, "AudioRecord read error: $read")
                    Thread.sleep(5)
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.e(TAG, "Audio capture loop error", e)
            }
        }
    }

    fun stop() {
        running.set(false)
        try {
            captureThread?.join(300)
        } catch (_: InterruptedException) {
        }
        captureThread = null
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
    }

    companion object {
        private const val TAG = "AudioCaptureSender"
        const val SAMPLE_RATE = 48000
        const val CHANNELS = 2
        // 20 ms of 48kHz 16-bit stereo PCM = 960 * 2 * 2 = 3840 bytes
        private const val CHUNK_BYTES = 3840
    }
}
