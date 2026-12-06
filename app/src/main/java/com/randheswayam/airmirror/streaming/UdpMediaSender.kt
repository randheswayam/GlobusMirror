// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 TAN GLOBUS AI

package com.randheswayam.airmirror.streaming

import com.randheswayam.airmirror.protocol.AirMirrorProtocol
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class UdpMediaSender(
    private val host: String,
    private val port: Int,
    private val streamType: Byte,
) : MediaSender {
    private var socket: DatagramSocket? = null
    private var address: InetAddress? = null
    private val frameCounter = AtomicInteger(0)
    private val bytesSentWindow = AtomicLong(0)

    override fun start() {
        address = InetAddress.getByName(host)
        socket = DatagramSocket().apply {
            sendBufferSize = 2 * 1024 * 1024
        }
    }

    override fun sendFrame(data: ByteArray, ptsUs: Long, isKeyFrame: Boolean) {
        val sock = socket ?: return
        val addr = address ?: return
        val frameId = frameCounter.incrementAndGet()
        val flags = if (isKeyFrame) AirMirrorProtocol.FLAG_KEYFRAME else 0
        val packets = AirMirrorProtocol.fragmentUdpFrame(
            streamType = streamType,
            flags = flags,
            frameId = frameId,
            ptsUs = ptsUs,
            data = data,
        )
        val pace = packets.size > 12
        for (i in packets.indices) {
            val pktBytes = packets[i]
            val packet = DatagramPacket(pktBytes, pktBytes.size, addr, port)
            sock.send(packet)
            bytesSentWindow.addAndGet(pktBytes.size.toLong())
            if (pace && (i and 7) == 7) {
                Thread.sleep(0, 150_000)
            }
        }
    }

    override fun consumeBytesSent(): Long = bytesSentWindow.getAndSet(0L)

    override fun stop() {
        try {
            socket?.close()
        } catch (_: Exception) {
        } finally {
            socket = null
        }
    }
}
