// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 TAN GLOBUS AI

package com.randheswayam.airmirror.input

import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Connects to the local `ShellInputServer` (127.0.0.1:27186) running as ADB shell UID 2000.
 * Returns `true` when the touch event was delivered via `InputManager`, or `false` so the caller
 * can fall back to `AirMirrorAccessibilityService`.
 *
 * The server only accepts a client that first sends the secret token the paired PC gave it at
 * start-up. The PC passes the same token to this app over the authenticated control connection
 * ([AirMirrorProtocol.MSG_SHELL_INPUT_TOKEN]), so no other app on the phone can inject touches.
 */
object ShellInputClient {
    private val lock = Any()
    private var socket: Socket? = null
    private var out: DataOutputStream? = null
    private var lastRetryMs: Long = 0L
    private var token: String? = null

    /** Called when the paired PC sends the server's secret. A new token forces a fresh handshake. */
    fun setToken(newToken: String?) {
        synchronized(lock) {
            val clean = newToken?.trim()?.takeIf { it.length >= 16 }
            if (clean != token) {
                token = clean
                closeLocked()
                lastRetryMs = 0L
            }
        }
    }

    fun isAvailable(): Boolean = synchronized(lock) {
        ensureConnected() != null
    }

    fun dispatch(action: Byte, pointerId: Int, normX: Float, normY: Float): Boolean {
        synchronized(lock) {
            val stream = ensureConnected() ?: return false
            return try {
                stream.writeByte(action.toInt() and 0xFF)
                stream.writeByte(pointerId and 0xFF)
                stream.writeFloat(normX)
                stream.writeFloat(normY)
                stream.flush()
                true
            } catch (_: Exception) {
                closeLocked()
                false
            }
        }
    }

    fun close() {
        synchronized(lock) {
            closeLocked()
        }
    }

    private fun ensureConnected(): DataOutputStream? {
        val existing = out
        if (existing != null && socket?.isClosed == false) return existing
        val secret = token ?: return null // no PC-issued token yet: use Accessibility instead
        val now = System.currentTimeMillis()
        if (now - lastRetryMs < 1_500L) return null
        lastRetryMs = now
        return try {
            val s = Socket().apply {
                tcpNoDelay = true
                connect(InetSocketAddress("127.0.0.1", ShellInputServer.PORT), 120)
            }
            val stream = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 1024))
            val secretBytes = secret.toByteArray(Charsets.UTF_8)
            stream.writeInt(ShellInputServer.HANDSHAKE_MAGIC)
            stream.writeShort(secretBytes.size)
            stream.write(secretBytes)
            stream.flush()
            socket = s
            out = stream
            stream
        } catch (_: Exception) {
            closeLocked()
            null
        }
    }

    private fun closeLocked() {
        runCatching { socket?.close() }
        socket = null
        out = null
    }
}
