// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 TAN GLOBUS AI

package com.randheswayam.airmirror

import com.randheswayam.airmirror.privacy.GameGuard
import com.randheswayam.airmirror.protocol.AirMirrorProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class ProtocolTest {

    @Test
    fun `fragmentUdpFrame splits large payload and preserves data`() {
        val payload = ByteArray(3000) { (it % 251).toByte() }
        val packets = AirMirrorProtocol.fragmentUdpFrame(
            streamType = AirMirrorProtocol.STREAM_VIDEO,
            flags = AirMirrorProtocol.FLAG_KEYFRAME,
            frameId = 42,
            ptsUs = 123456789L,
            data = payload,
        )

        assertEquals(3, packets.size)
        val reassembled = ByteArrayOutputStream()
        for (pkt in packets) {
            assertTrue(pkt.size <= AirMirrorProtocol.UDP_HEADER_SIZE + AirMirrorProtocol.MAX_UDP_PAYLOAD)
            reassembled.write(pkt, AirMirrorProtocol.UDP_HEADER_SIZE, pkt.size - AirMirrorProtocol.UDP_HEADER_SIZE)
        }
        assertArrayEquals(payload, reassembled.toByteArray())
    }

    @Test
    fun `tcp message roundtrip works for pair response`() {
        val baos = ByteArrayOutputStream()
        val out = DataOutputStream(baos)
        val req = AirMirrorProtocol.buildPairRequest("123456", "Pixel 9")
        AirMirrorProtocol.writeTcpMessage(out, AirMirrorProtocol.MSG_PAIR_REQUEST, req)

        val input = DataInputStream(ByteArrayInputStream(baos.toByteArray()))
        val (type, payload) = AirMirrorProtocol.readTcpMessage(input)
        assertEquals(AirMirrorProtocol.MSG_PAIR_REQUEST, type)
        assertArrayEquals(req, payload)
    }

    @Test
    fun `pair response parses optional PC LAN IP and stays compatible without it`() {
        val token = "abcd".toByteArray()
        val ip = "192.168.1.4".toByteArray()
        val withIp = java.nio.ByteBuffer.allocate(1 + 4 + token.size + 4 + 4 + ip.size)
            .put(AirMirrorProtocol.PAIR_OK).putInt(token.size).put(token)
            .putShort(27184.toShort()).putShort(27185.toShort())
            .putInt(ip.size).put(ip).array()
        val parsed = AirMirrorProtocol.parsePairResponse(withIp)
        assertEquals(27184, parsed.videoPort)
        assertEquals(27185, parsed.audioPort)
        assertEquals("192.168.1.4", parsed.pcLanIp)

        val legacy = withIp.copyOf(1 + 4 + token.size + 4)
        val parsedLegacy = AirMirrorProtocol.parsePairResponse(legacy)
        assertEquals(27184, parsedLegacy.videoPort)
        assertEquals(null, parsedLegacy.pcLanIp)
    }

    @Test
    fun `heartbeat payload carries clock data and stays readable by old parser`() {
        val payload = AirMirrorProtocol.buildHeartbeatPayload(1234L, 5_000_000L, 7)
        assertEquals(20, payload.size)
        assertEquals(1234L, AirMirrorProtocol.parseHeartbeatPayload(payload))
        val buf = java.nio.ByteBuffer.wrap(payload)
        buf.long
        assertEquals(5_000_000L, buf.long)
        assertEquals(7, buf.int)
    }

    @Test
    fun `remote settings parses all four resolution indices and bitrates`() {
        for ((idx, mbps) in listOf(0 to 6, 1 to 10, 2 to 16, 3 to 24)) {
            val raw = java.nio.ByteBuffer.allocate(7)
                .put(idx.toByte())
                .put(60.toByte())
                .putInt(mbps * 1_000_000)
                .put(1.toByte())
                .array()
            val parsed = AirMirrorProtocol.parseRemoteSettings(raw)
            assertEquals(idx, parsed.resolutionIdx)
            assertEquals(60, parsed.fps)
            assertEquals(mbps, parsed.bitrateMbps)
            assertTrue(parsed.audioEnabled)
        }
    }

    @Test
    fun privacyPayloadRoundTrip() {
        assertEquals(AirMirrorProtocol.MSG_PRIVACY, 0x0A.toByte())
        assertEquals(true, AirMirrorProtocol.parsePrivacyPayload(AirMirrorProtocol.buildPrivacyPayload(true)))
        assertEquals(false, AirMirrorProtocol.parsePrivacyPayload(AirMirrorProtocol.buildPrivacyPayload(false)))
        assertEquals(false, AirMirrorProtocol.parsePrivacyPayload(ByteArray(0)))
    }

    @Test
    fun gameGuardStatePrivacyRules() {
        assertFalse(GameGuard.State(enabled = true, detecting = false, foregroundIsGame = false).isPrivate)
        assertTrue(GameGuard.State(enabled = true, detecting = true, foregroundIsGame = false).isPrivate)
        assertFalse(GameGuard.State(enabled = true, detecting = true, foregroundIsGame = true).isPrivate)
        assertFalse(GameGuard.State(enabled = false, detecting = true, foregroundIsGame = false).isPrivate)
    }
}
