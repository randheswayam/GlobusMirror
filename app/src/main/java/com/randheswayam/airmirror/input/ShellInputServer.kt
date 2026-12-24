// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 TAN GLOBUS AI

package com.randheswayam.airmirror.input

import android.graphics.Point
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.lang.reflect.Method
import java.security.MessageDigest
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * scrcpy-style low-latency multi-touch daemon started via `adb shell app_process` (UID 2000 / shell).
 *
 * Why this exists alongside AccessibilityService:
 * 1. Works immediately over USB (and persists over Wi-Fi until phone reboot) WITHOUT requiring the
 *    user to enable Accessibility Service (which OEM ROMs like Vivo OriginOS reset on reinstall).
 * 2. Injects real hardware-grade `SOURCE_TOUCHSCREEN` multi-pointer `MotionEvent`s via
 *    `InputManagerGlobal` / `InputManager` (no `FLAG_IS_GENERATED_GESTURE`, 0ms stroke delay,
 *    up to 16 simultaneous fingers) — required by UE4/anti-cheat games such as BGMI.
 */
object ShellInputServer {
    const val PORT = 27186
    /** "GMSI": first 4 bytes a client must send, followed by a 2-byte length and the token. */
    const val HANDSHAKE_MAGIC = 0x474D5349
    private const val MAX_POINTERS = 16
    /** Exit when no authorised app has been connected for this long (no idle injector left behind). */
    private const val IDLE_EXIT_MS = 4 * 60 * 60 * 1000L

    @Volatile private var secret: ByteArray? = null
    @Volatile private var activeClients = 0
    @Volatile private var lastActivityMs = 0L
    @Volatile private var currentClient: Socket? = null

    private const val ACTION_DOWN: Int = 0
    private const val ACTION_MOVE: Int = 1
    private const val ACTION_UP: Int = 2
    private const val ACTION_TAP: Int = 3

    private class Slot(
        var clientId: Int = -1,
        var x: Float = 0f,
        var y: Float = 0f,
        var active: Boolean = false,
    )

    private val slots = Array(MAX_POINTERS) { Slot() }
    private var downTimeMs: Long = 0L

    private var inputManagerTarget: Any? = null
    private var injectMethod: Method? = null
    private var displayGlobalTarget: Any? = null
    private var getRealDisplayMethod: Method? = null

    @JvmStatic
    fun main(args: Array<String>) {
        if (Looper.getMainLooper() == null) {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        }
        // The PC passes a random secret as the only argument. Without one, refuse to run:
        // an unauthenticated touch injector on localhost could be used by any app.
        val token = args.firstOrNull()?.trim()
        if (token == null || token.length < 16) {
            println("GlobusMirror ShellInputServer: missing token, not starting")
            return
        }
        secret = token.toByteArray(Charsets.UTF_8)
        initReflection()

        val server = try {
            ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"))
        } catch (_: Exception) {
            // Already running on 127.0.0.1:27186
            return
        }

        println("GlobusMirror ShellInputServer listening on 127.0.0.1:$PORT")
        lastActivityMs = SystemClock.uptimeMillis()
        Thread({
            while (true) {
                Thread.sleep(60_000L)
                if (activeClients == 0 && SystemClock.uptimeMillis() - lastActivityMs > IDLE_EXIT_MS) {
                    println("GlobusMirror ShellInputServer: idle, exiting")
                    runCatching { server.close() }
                    System.exit(0)
                }
            }
        }, "ShellInputIdle").apply {
            isDaemon = true
            start()
        }
        while (true) {
            val client = try {
                server.accept()
            } catch (_: Exception) {
                break
            }
            client.tcpNoDelay = true
            Thread({ handleClient(client) }, "ShellInputClient").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun initReflection() {
        // Android 14+ (including Android 16): InputManagerGlobal.getInstance().injectInputEvent(InputEvent, int)
        // Android 7-13: InputManager.getInstance().injectInputEvent(InputEvent, int)
        val candidates = listOf(
            "android.hardware.input.InputManagerGlobal",
            "android.hardware.input.InputManager",
        )
        for (clsName in candidates) {
            try {
                val cls = Class.forName(clsName)
                val inst = cls.getMethod("getInstance").invoke(null)
                val m = cls.getMethod(
                    "injectInputEvent",
                    android.view.InputEvent::class.java,
                    Int::class.javaPrimitiveType,
                )
                inputManagerTarget = inst
                injectMethod = m
                break
            } catch (_: Throwable) {
            }
        }

        try {
            val dmgCls = Class.forName("android.hardware.display.DisplayManagerGlobal")
            displayGlobalTarget = dmgCls.getMethod("getInstance").invoke(null)
            getRealDisplayMethod = dmgCls.getMethod("getRealDisplay", Int::class.javaPrimitiveType)
        } catch (_: Throwable) {
        }
    }

    private fun getRotatedScreenSize(): Pair<Int, Int> {
        try {
            val disp = getRealDisplayMethod?.invoke(displayGlobalTarget, 0) as? android.view.Display
            if (disp != null) {
                val pt = Point()
                @Suppress("DEPRECATION")
                disp.getRealSize(pt)
                val rot = disp.rotation
                val longSide = maxOf(pt.x, pt.y)
                val shortSide = minOf(pt.x, pt.y)
                return if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
                    longSide to shortSide
                } else {
                    shortSide to longSide
                }
            }
        } catch (_: Throwable) {
        }
        return 1080 to 2400
    }

    private fun handleClient(socket: Socket) {
        var authorised = false
        try {
            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 4096))
            socket.soTimeout = 2_000
            if (input.readInt() != HANDSHAKE_MAGIC) return
            val len = input.readUnsignedShort()
            if (len !in 16..128) return
            val offered = ByteArray(len)
            input.readFully(offered)
            val expected = secret ?: return
            if (!MessageDigest.isEqual(offered, expected)) return
            socket.soTimeout = 0
            authorised = true
            synchronized(slots) {
                // One app session at a time: a newer authorised connection replaces the old one.
                currentClient?.let { old -> if (old !== socket) runCatching { old.close() } }
                currentClient = socket
                activeClients++
                lastActivityMs = SystemClock.uptimeMillis()
            }
            while (true) {
                val action = input.readUnsignedByte()
                val pointerId = input.readUnsignedByte()
                val normX = input.readFloat()
                val normY = input.readFloat()
                synchronized(slots) {
                    processEvent(action, pointerId, normX, normY)
                }
            }
        } catch (_: EOFException) {
        } catch (_: Throwable) {
        } finally {
            if (authorised) {
                synchronized(slots) {
                    releaseAllActive()
                    activeClients = (activeClients - 1).coerceAtLeast(0)
                    if (currentClient === socket) currentClient = null
                    lastActivityMs = SystemClock.uptimeMillis()
                }
            }
            runCatching { socket.close() }
        }
    }

    private fun processEvent(action: Int, clientPointerId: Int, normX: Float, normY: Float) {
        val (sw, sh) = getRotatedScreenSize()
        val px = (normX.coerceIn(0f, 1f) * sw).coerceIn(1f, (sw - 1).toFloat())
        val py = (normY.coerceIn(0f, 1f) * sh).coerceIn(1f, (sh - 1).toFloat())

        when (action) {
            ACTION_DOWN -> pointerDown(clientPointerId, px, py)
            ACTION_MOVE -> pointerMove(clientPointerId, px, py)
            ACTION_UP -> pointerUp(clientPointerId, px, py)
            ACTION_TAP -> {
                pointerDown(clientPointerId, px, py)
                pointerUp(clientPointerId, px, py)
            }
        }
    }

    private fun findSlotByClient(clientId: Int): Int {
        for (i in slots.indices) {
            if (slots[i].active && slots[i].clientId == clientId) return i
        }
        return -1
    }

    private fun allocateSlot(clientId: Int): Int {
        val existing = findSlotByClient(clientId)
        if (existing >= 0) return existing
        for (i in slots.indices) {
            if (!slots[i].active) return i
        }
        return -1
    }

    private fun pointerDown(clientId: Int, x: Float, y: Float) {
        val existing = findSlotByClient(clientId)
        if (existing >= 0) {
            pointerMove(clientId, x, y)
            return
        }
        val slotIdx = allocateSlot(clientId)
        if (slotIdx < 0) return

        val wasEmpty = slots.none { it.active }
        val now = SystemClock.uptimeMillis()
        if (wasEmpty) downTimeMs = now

        slots[slotIdx].apply {
            this.clientId = clientId
            this.x = x
            this.y = y
            this.active = true
        }
        emitMotionEvent(
            now = now,
            changedSlot = slotIdx,
            isDown = true,
            isUp = false,
        )
    }

    private fun pointerMove(clientId: Int, x: Float, y: Float) {
        val slotIdx = findSlotByClient(clientId)
        if (slotIdx < 0) return
        slots[slotIdx].x = x
        slots[slotIdx].y = y
        emitMotionEvent(
            now = SystemClock.uptimeMillis(),
            changedSlot = slotIdx,
            isDown = false,
            isUp = false,
        )
    }

    private fun pointerUp(clientId: Int, x: Float, y: Float) {
        val slotIdx = findSlotByClient(clientId)
        if (slotIdx < 0) return
        slots[slotIdx].x = x
        slots[slotIdx].y = y
        emitMotionEvent(
            now = SystemClock.uptimeMillis(),
            changedSlot = slotIdx,
            isDown = false,
            isUp = true,
        )
        slots[slotIdx].active = false
        slots[slotIdx].clientId = -1
    }

    private fun releaseAllActive() {
        for (i in slots.indices) {
            if (slots[i].active) {
                emitMotionEvent(
                    now = SystemClock.uptimeMillis(),
                    changedSlot = i,
                    isDown = false,
                    isUp = true,
                )
                slots[i].active = false
                slots[i].clientId = -1
            }
        }
    }

    private fun emitMotionEvent(now: Long, changedSlot: Int, isDown: Boolean, isUp: Boolean) {
        val inject = injectMethod ?: return
        val target = inputManagerTarget ?: return

        val activeIndices = ArrayList<Int>(MAX_POINTERS)
        for (i in slots.indices) {
            if (slots[i].active) activeIndices.add(i)
        }
        val count = activeIndices.size
        if (count == 0) return

        val changedPos = activeIndices.indexOf(changedSlot)
        if (changedPos < 0) return

        val action = when {
            isDown && count == 1 -> MotionEvent.ACTION_DOWN
            isDown -> MotionEvent.ACTION_POINTER_DOWN or (changedPos shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            isUp && count == 1 -> MotionEvent.ACTION_UP
            isUp -> MotionEvent.ACTION_POINTER_UP or (changedPos shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            else -> MotionEvent.ACTION_MOVE
        }

        val props = Array(count) { idx ->
            MotionEvent.PointerProperties().apply {
                id = activeIndices[idx]
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(count) { idx ->
            val s = slots[activeIndices[idx]]
            MotionEvent.PointerCoords().apply {
                x = s.x
                y = s.y
                pressure = if (isUp && idx == changedPos) 0f else 1f
                size = 0.05f
            }
        }

        val ev = MotionEvent.obtain(
            downTimeMs,
            now,
            action,
            count,
            props,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0,
        )
        try {
            inject.invoke(target, ev, 0) // 0 = INJECT_INPUT_EVENT_MODE_ASYNC
        } catch (_: Throwable) {
        } finally {
            ev.recycle()
        }
    }
}
