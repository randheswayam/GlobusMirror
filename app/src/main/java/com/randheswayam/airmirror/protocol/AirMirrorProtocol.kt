// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 TAN GLOBUS AI

package com.randheswayam.airmirror.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object AirMirrorProtocol {
    const val DEFAULT_CONTROL_PORT = 27183
    const val DEFAULT_VIDEO_PORT = 27184
    const val DEFAULT_AUDIO_PORT = 27185

    // mDNS service type (without trailing dot for NsdManager)
    const val MDNS_SERVICE_TYPE = "_airmirror._tcp."

    // TCP Control Message Types
    const val MSG_PAIR_REQUEST: Byte = 0x01
    const val MSG_PAIR_RESPONSE: Byte = 0x02
    const val MSG_STREAM_CONFIG: Byte = 0x03
    const val MSG_HEARTBEAT_PING: Byte = 0x04
    const val MSG_HEARTBEAT_PONG: Byte = 0x05
    const val MSG_STOP_STREAM: Byte = 0x06
    const val MSG_INPUT_EVENT: Byte = 0x07
    const val MSG_REMOTE_SETTINGS: Byte = 0x08
    const val MSG_REQUEST_KEYFRAME: Byte = 0x09
    /** Phone -> PC, 1 byte: 1 = a non-game app is in front (PC shows black, mutes, sends no input), 0 = game. */
    const val MSG_PRIVACY: Byte = 0x0A
    /** PC -> phone: secret that unlocks the local ShellInputServer for this app only (UTF-8). */
    const val MSG_SHELL_INPUT_TOKEN: Byte = 0x0B

    // Input actions (PC -> Android)
    const val INPUT_ACTION_DOWN: Byte = 0
    const val INPUT_ACTION_MOVE: Byte = 1
    const val INPUT_ACTION_UP: Byte = 2
    const val INPUT_ACTION_TAP: Byte = 3

    // Pair response status
    const val PAIR_OK: Byte = 0x00
    const val PAIR_INVALID_CODE: Byte = 0x01

    // UDP Media Framing
    const val UDP_MAGIC: Short = 0x414D // "AM"
    const val UDP_HEADER_SIZE = 20
    const val MAX_UDP_PAYLOAD = 1300

    const val STREAM_VIDEO: Byte = 0x01
    const val STREAM_AUDIO: Byte = 0x02
    /** TCP (USB) video with an 8-byte capture timestamp (us, monotonic) before the frame data. */
    const val STREAM_VIDEO_TS: Byte = 0x03

    const val FLAG_KEYFRAME: Int = 0x01
    const val FLAG_END_OF_FRAME: Int = 0x02

    fun writeTcpMessage(out: DataOutputStream, type: Byte, payload: ByteArray) {
        synchronized(out) {
            out.writeInt(1 + payload.size)
            out.writeByte(type.toInt())
            if (payload.isNotEmpty()) {
                out.write(payload)
            }
            out.flush()
        }
    }

    fun readTcpMessage(input: DataInputStream): Pair<Byte, ByteArray> {
        val totalLen = input.readInt()
        require(totalLen in 1..(1024 * 1024)) { "Invalid TCP message length: $totalLen" }
        val type = input.readByte()
        val payload = ByteArray(totalLen - 1)
        if (payload.isNotEmpty()) {
            input.readFully(payload)
        }
        return type to payload
    }

    fun buildPairRequest(codeOrToken: String, deviceName: String): ByteArray {
        val codeBytes = codeOrToken.toByteArray(Charsets.UTF_8)
        val nameBytes = deviceName.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(8 + codeBytes.size + nameBytes.size).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(codeBytes.size)
        buf.put(codeBytes)
        buf.putInt(nameBytes.size)
        buf.put(nameBytes)
        return buf.array()
    }

    data class PairResponse(
        val status: Byte,
        val token: String,
        val videoPort: Int,
        val audioPort: Int,
        /** PC's Wi-Fi IP (null from older receivers): used to fall back from USB to Wi-Fi. */
        val pcLanIp: String? = null,
    )

    fun parsePairResponse(payload: ByteArray): PairResponse {
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val status = buf.get()
        val tokenLen = buf.int
        val tokenBytes = ByteArray(tokenLen)
        buf.get(tokenBytes)
        val videoPort = buf.short.toInt() and 0xFFFF
        val audioPort = buf.short.toInt() and 0xFFFF
        var lanIp: String? = null
        if (buf.remaining() >= 4) {
            val ipLen = buf.int
            if (ipLen in 1..64 && buf.remaining() >= ipLen) {
                val ipBytes = ByteArray(ipLen)
                buf.get(ipBytes)
                lanIp = String(ipBytes, Charsets.UTF_8).takeIf { it.isNotBlank() && it != "127.0.0.1" }
            }
        }
        return PairResponse(
            status = status,
            token = String(tokenBytes, Charsets.UTF_8),
            videoPort = videoPort,
            audioPort = audioPort,
            pcLanIp = lanIp,
        )
    }

    fun buildStreamConfig(
        width: Int,
        height: Int,
        fps: Int,
        codecId: Byte,
        bitrateBps: Int,
        audioEnabled: Boolean,
        sampleRate: Int = 48000,
        channels: Int = 2,
    ): ByteArray {
        val buf = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
        buf.putShort(width.toShort())
        buf.putShort(height.toShort())
        buf.put(fps.toByte())
        buf.put(codecId)
        buf.putInt(bitrateBps)
        buf.put(if (audioEnabled) 1.toByte() else 0.toByte())
        buf.putInt(sampleRate)
        buf.put(channels.toByte())
        return buf.array()
    }

    /**
     * Ping payload: [elapsedRealtime ms 8][monotonic us 8][last RTT ms 4].
     * The PC echoes it back (RTT) and uses the last two fields to line up the phone's clock
     * with its own, so it can show true capture-to-screen latency.
     */
    fun buildHeartbeatPayload(timestampMs: Long, monotonicUs: Long, lastRttMs: Int): ByteArray {
        return ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
            .putLong(timestampMs).putLong(monotonicUs).putInt(lastRttMs.coerceAtLeast(0)).array()
    }

    fun buildPrivacyPayload(isPrivate: Boolean): ByteArray = byteArrayOf(if (isPrivate) 1 else 0)

    fun parsePrivacyPayload(payload: ByteArray): Boolean = payload.isNotEmpty() && payload[0] == 1.toByte()

    fun parseHeartbeatPayload(payload: ByteArray): Long {
        return ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).long
    }

    data class InputEvent(
        val action: Byte,
        val pointerId: Int,
        val normX: Float,
        val normY: Float,
    )

    fun parseInputEvent(payload: ByteArray): InputEvent {
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val action = buf.get()
        val pointerId = buf.get().toInt() and 0xFF
        val normX = buf.float.coerceIn(0f, 1f)
        val normY = buf.float.coerceIn(0f, 1f)
        return InputEvent(action, pointerId, normX, normY)
    }

    data class RemoteSettings(
        val resolutionIdx: Int,
        val fps: Int,
        val bitrateMbps: Int,
        val audioEnabled: Boolean,
    )

    fun parseRemoteSettings(payload: ByteArray): RemoteSettings {
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val resIdx = buf.get().toInt() and 0xFF
        val fps = buf.get().toInt() and 0xFF
        val bitrateBps = buf.int
        val audioEnabled = buf.get() != 0.toByte()
        return RemoteSettings(
            resolutionIdx = resIdx,
            fps = fps,
            bitrateMbps = (bitrateBps / 1_000_000).coerceIn(4, 30),
            audioEnabled = audioEnabled,
        )
    }

    fun fragmentUdpFrame(
        streamType: Byte,
        flags: Int,
        frameId: Int,
        ptsUs: Long,
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size,
    ): List<ByteArray> {
        if (length <= 0) return emptyList()
        val fragCount = (length + MAX_UDP_PAYLOAD - 1) / MAX_UDP_PAYLOAD
        val packets = ArrayList<ByteArray>(fragCount)
        var pos = offset
        for (fragIdx in 0 until fragCount) {
            val chunkLen = minOf(MAX_UDP_PAYLOAD, (offset + length) - pos)
            val isLast = fragIdx == fragCount - 1
            val pktFlags = if (isLast) (flags or FLAG_END_OF_FRAME) else flags
            val packet = ByteArray(UDP_HEADER_SIZE + chunkLen)
            val hdr = ByteBuffer.wrap(packet, 0, UDP_HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
            hdr.putShort(UDP_MAGIC)
            hdr.put(streamType)
            hdr.put(pktFlags.toByte())
            hdr.putInt(frameId)
            hdr.putShort(fragIdx.toShort())
            hdr.putShort(fragCount.toShort())
            hdr.putLong(ptsUs)
            System.arraycopy(data, pos, packet, UDP_HEADER_SIZE, chunkLen)
            packets.add(packet)
            pos += chunkLen
        }
        return packets
    }
}
