// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 TAN GLOBUS AI

package com.randheswayam.airmirror.streaming

import com.randheswayam.airmirror.protocol.AirMirrorProtocol
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong

class TcpMediaSender(
    private val host: String,
    private val port: Int,
    private val streamType: Byte,
) : MediaSender {
    private var socket: Socket? = null
    private var out: DataOutputStream? = null
    private val bytesSentWindow = AtomicLong(0)

    override fun start() {
        // Note: connect() must be outside apply{}: inside it, `port` would resolve to
        // Socket.port (0 while unconnected) instead of this sender's target port.
        val sock = Socket().apply {
            tcpNoDelay = true
            sendBufferSize = 512 * 1024
        }
        sock.connect(InetSocketAddress(host, port), 1500)
        socket = sock
        out = DataOutputStream(sock.getOutputStream())
    }

    override fun sendFrame(data: ByteArray, ptsUs: Long, isKeyFrame: Boolean) {
        val stream = out ?: return
        if (streamType == AirMirrorProtocol.STREAM_VIDEO) {
            // Video carries its capture timestamp so the PC can measure real latency.
            synchronized(stream) {
                stream.writeInt(1 + 8 + data.size)
                stream.writeByte(AirMirrorProtocol.STREAM_VIDEO_TS.toInt())
                stream.writeLong(ptsUs)
                stream.write(data)
                stream.flush()
            }
            bytesSentWindow.addAndGet((13 + data.size).toLong())
        } else {
            AirMirrorProtocol.writeTcpMessage(stream, streamType, data)
            bytesSentWindow.addAndGet((5 + data.size).toLong())
        }
    }

    override fun consumeBytesSent(): Long = bytesSentWindow.getAndSet(0L)

    override fun stop() {
        try {
            socket?.close()
        } catch (_: Exception) {
        } finally {
            out = null
            socket = null
        }
    }
}
