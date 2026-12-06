// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 TAN GLOBUS AI

package com.randheswayam.airmirror.streaming

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import com.randheswayam.airmirror.model.VideoCodec
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class VideoEncoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrateBps: Int,
    private val codec: VideoCodec,
    private val onEncodedFrame: (data: ByteArray, ptsUs: Long, isKeyFrame: Boolean) -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    private var mediaCodec: MediaCodec? = null
    var inputSurface: Surface? = null
        private set

    private val running = AtomicBoolean(false)
    private var drainThread: Thread? = null
    private var cachedCodecConfig: ByteArray? = null

    private val encodedFramesWindow = AtomicInteger(0)
    private val droppedFramesTotal = AtomicInteger(0)

    fun start() {
        val format = MediaFormat.createVideoFormat(codec.mimeType, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            )
            // scrcpy SurfaceEncoder essential: re-emit frame after 100ms idle so static screens never stall
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) // zero B-frame reordering delay
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                setInteger(MediaFormat.KEY_PRIORITY, 0) // 0 = realtime priority
            }
        }

        val encoder = MediaCodec.createEncoderByType(codec.mimeType)
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            Log.w(TAG, "CBR/low-latency config failed, retrying with basic format", e)
            val fallback = MediaFormat.createVideoFormat(codec.mimeType, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            }
            encoder.configure(fallback, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }

        inputSurface = encoder.createInputSurface()
        encoder.start()
        mediaCodec = encoder
        running.set(true)

        drainThread = Thread(::drainLoop, "GlobusMirror-VideoEncoder").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun requestKeyFrame() {
        val encoder = mediaCodec ?: return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            encoder.setParameters(params)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to request sync frame", e)
        }
    }

    private fun drainLoop() {
        val encoder = mediaCodec ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        try {
            while (running.get()) {
                val outIndex = encoder.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIndex >= 0 -> {
                        val outBuf = encoder.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val data = ByteArray(bufferInfo.size)
                            outBuf.get(data)

                            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isKeyFrame = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                            if (isConfig) {
                                cachedCodecConfig = data
                                onEncodedFrame(data, bufferInfo.presentationTimeUs, true)
                            } else if (isKeyFrame) {
                                val config = cachedCodecConfig
                                if (config != null) {
                                    val combined = ByteArray(config.size + data.size)
                                    System.arraycopy(config, 0, combined, 0, config.size)
                                    System.arraycopy(data, 0, combined, config.size, data.size)
                                    onEncodedFrame(combined, bufferInfo.presentationTimeUs, true)
                                } else {
                                    onEncodedFrame(data, bufferInfo.presentationTimeUs, true)
                                }
                                encodedFramesWindow.incrementAndGet()
                            } else {
                                onEncodedFrame(data, bufferInfo.presentationTimeUs, false)
                                encodedFramesWindow.incrementAndGet()
                            }
                        }
                        encoder.releaseOutputBuffer(outIndex, false)
                    }
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        Log.i(TAG, "Encoder output format changed: ${encoder.outputFormat}")
                    }
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                Log.e(TAG, "Encoder drain error", t)
                droppedFramesTotal.incrementAndGet()
                onError(t)
            }
        }
    }

    fun consumeEncodedFps(): Int = encodedFramesWindow.getAndSet(0)

    fun getDroppedFrames(): Int = droppedFramesTotal.get()

    fun stop() {
        running.set(false)
        try {
            drainThread?.join(500)
        } catch (_: InterruptedException) {
        }
        drainThread = null
        try {
            mediaCodec?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaCodec?.release()
        } catch (_: Exception) {
        }
        try {
            inputSurface?.release()
        } catch (_: Exception) {
        }
        mediaCodec = null
        inputSurface = null
    }

    companion object {
        private const val TAG = "VideoEncoder"
        private val capsCache = ConcurrentHashMap<String, MediaCodecInfo.VideoCapabilities>()

        private fun getCachedCapabilities(mime: String): MediaCodecInfo.VideoCapabilities? {
            capsCache[mime]?.let { return it }
            return try {
                val probe = MediaCodec.createEncoderByType(mime)
                try {
                    probe.codecInfo.getCapabilitiesForType(mime).videoCapabilities?.also {
                        capsCache[mime] = it
                    }
                } finally {
                    probe.release()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not read encoder capabilities for $mime", e)
                null
            }
        }

        /**
         * Shrinks the requested size / frame rate until the device's hardware encoder accepts it.
         * Keeps the aspect ratio and 16-px alignment. Returns (width, height, fps).
         */
        fun fitToEncoder(mime: String, width: Int, height: Int, fps: Int): Triple<Int, Int, Int> {
            val caps = getCachedCapabilities(mime) ?: return Triple(width, height, fps)

            fun align(v: Int): Int = maxOf(16, (v / 16) * 16)
            var w = align(width)
            var h = align(height)
            var guard = 0
            while (!caps.isSizeSupported(w, h) && guard++ < 30) {
                w = align((w * 0.9).toInt())
                h = align((h * 0.9).toInt())
            }
            if (!caps.isSizeSupported(w, h)) {
                Log.w(TAG, "No supported size found near ${width}x$height for $mime")
                return Triple(width, height, fps)
            }
            var f = fps
            if (!caps.areSizeAndRateSupported(w, h, f.toDouble())) {
                val maxFps = try {
                    caps.getSupportedFrameRatesFor(w, h).upper.toInt()
                } catch (_: Exception) {
                    60
                }
                f = minOf(f, maxFps).coerceAtLeast(24)
            }
            if (w != width || h != height || f != fps) {
                Log.i(TAG, "Encoder limits: ${width}x$height@$fps -> ${w}x$h@$f ($mime)")
            }
            return Triple(w, h, f)
        }
    }
}
