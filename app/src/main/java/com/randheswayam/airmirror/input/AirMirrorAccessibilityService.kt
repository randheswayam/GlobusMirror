// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 TAN GLOBUS AI

package com.randheswayam.airmirror.input

import com.randheswayam.airmirror.privacy.GameGuard
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.randheswayam.airmirror.protocol.AirMirrorProtocol

class AirMirrorAccessibilityService : AccessibilityService() {

    /**
     * One finger. [lastX]/[lastY] is where the last dispatched stroke of this finger ended:
     * Android requires a continued stroke to start exactly there, otherwise the whole
     * gesture is cancelled (this broke aim, joystick and drags before).
     */
    private class Finger(
        var x: Float,
        var y: Float,
    ) {
        var lastX = x
        var lastY = y
        var stroke: GestureDescription.StrokeDescription? = null
        var ending = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    // All finger state is touched on the main thread only.
    private val fingers = LinkedHashMap<Int, Finger>()
    // A finger pressed again while its previous stroke is still being lifted.
    private val pendingDowns = LinkedHashMap<Int, Finger>()
    private var gestureInFlight = false
    private var dirty = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        GameGuard.init(this)
        GameGuard.setDetecting(true)
        runCatching {
            rootInActiveWindow?.packageName?.toString()?.let { pkg ->
                GameGuard.onWindowChanged(this, pkg, null)
            }
        }
        Log.i(TAG, "AirMirrorAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // Which app is in front: used by games-only privacy mode.
            GameGuard.onWindowChanged(this, event.packageName?.toString(), event.className?.toString())
        }
    }

    override fun onInterrupt() {
        mainHandler.post { resetAll() }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        GameGuard.setDetecting(false)
        mainHandler.post { resetAll() }
        super.onDestroy()
    }

    fun dispatchTouch(action: Byte, pointerId: Int, normX: Float, normY: Float) {
        // No throttling here: moves are merged in flush(), so the latest position is never lost.
        val (screenW, screenH) = getScreenSize()
        val x = (normX.coerceIn(0f, 1f) * screenW).coerceIn(1f, (screenW - 1).toFloat())
        val y = (normY.coerceIn(0f, 1f) * screenH).coerceIn(1f, (screenH - 1).toFloat())

        mainHandler.post {
            handleOnMainThread(action, pointerId, x, y)
        }
    }

    private fun resetAll() {
        fingers.clear()
        pendingDowns.clear()
        gestureInFlight = false
        dirty = false
    }

    private fun handleOnMainThread(action: Byte, pointerId: Int, x: Float, y: Float) {
        when (action) {
            AirMirrorProtocol.INPUT_ACTION_TAP -> {
                // A short press: down and up in the same stroke.
                val f = Finger(x, y).apply { ending = true }
                if (fingers.containsKey(pointerId)) pendingDowns[pointerId] = f else fingers[pointerId] = f
            }
            AirMirrorProtocol.INPUT_ACTION_DOWN -> {
                val existing = fingers[pointerId]
                if (existing != null && existing.stroke != null) {
                    // Same finger pressed again before its lift was sent: lift first, then press.
                    existing.ending = true
                    pendingDowns[pointerId] = Finger(x, y)
                } else {
                    fingers[pointerId] = Finger(x, y)
                }
            }
            AirMirrorProtocol.INPUT_ACTION_MOVE -> {
                val f = pendingDowns[pointerId] ?: fingers[pointerId] ?: return
                f.x = x
                f.y = y
            }
            AirMirrorProtocol.INPUT_ACTION_UP -> {
                val pending = pendingDowns[pointerId]
                if (pending != null) {
                    pending.x = x
                    pending.y = y
                    pending.ending = true
                } else {
                    val f = fingers[pointerId] ?: return
                    f.x = x
                    f.y = y
                    f.ending = true
                }
            }
            else -> return
        }
        dirty = true
        if (!gestureInFlight) flush()
    }

    /** Sends one gesture containing every active finger, continuing strokes where possible. */
    private fun flush() {
        if (gestureInFlight) return
        if (fingers.isEmpty()) {
            if (pendingDowns.isEmpty()) return
            fingers.putAll(pendingDowns)
            pendingDowns.clear()
        }
        dirty = false
        val builder = GestureDescription.Builder()
        val max = GestureDescription.getMaxStrokeCount()
        val finished = ArrayList<Int>()
        var added = 0
        for ((id, f) in fingers) {
            if (added >= max) break
            val willContinue = !f.ending && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            val prev = f.stroke
            val path = Path().apply {
                if (prev == null) {
                    moveTo(f.x, f.y)
                } else {
                    moveTo(f.lastX, f.lastY) // must start where the previous stroke ended
                }
                lineTo(f.x, f.y)
            }
            val duration = if (prev == null && f.ending) TAP_MS else STEP_MS
            val stroke = if (prev != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                prev.continueStroke(path, 0L, duration, willContinue)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                GestureDescription.StrokeDescription(path, 0L, duration, willContinue)
            } else {
                GestureDescription.StrokeDescription(path, 0L, maxOf(duration, TAP_MS))
            }
            builder.addStroke(stroke)
            added++
            f.lastX = f.x
            f.lastY = f.y
            if (willContinue) f.stroke = stroke else finished.add(id)
        }
        for (id in finished) {
            fingers.remove(id)
            pendingDowns.remove(id)?.let { fingers[id] = it } // re-press queued behind the lift
        }
        if (added == 0) return

        gestureInFlight = true
        val ok = try {
            dispatchGesture(
                builder.build(),
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        gestureInFlight = false
                        if (dirty || pendingDowns.isNotEmpty() || fingers.values.any { it.stroke == null }) flush()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        // System or user touch interrupted us: start every held finger fresh.
                        gestureInFlight = false
                        for (f in fingers.values) f.stroke = null
                        if (fingers.isNotEmpty()) {
                            dirty = true
                            flush()
                        }
                    }
                },
                mainHandler,
            )
        } catch (e: Exception) {
            Log.w(TAG, "dispatchGesture failed", e)
            false
        }
        if (!ok) {
            gestureInFlight = false
            for (f in fingers.values) f.stroke = null
        }
    }

    private fun getScreenSize(): Pair<Int, Int> {
        val dmMgr = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val d = dmMgr.getDisplay(Display.DEFAULT_DISPLAY)
        if (d != null) {
            val p = android.graphics.Point()
            @Suppress("DEPRECATION")
            d.getRealSize(p)
            val rot = d.rotation
            val longSide = maxOf(p.x, p.y)
            val shortSide = minOf(p.x, p.y)
            // Always match active display orientation (e.g. 2750x1260 in BGMI landscape)
            return if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
                longSide to shortSide
            } else {
                shortSide to longSide
            }
        }
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    companion object {
        private const val TAG = "AirMirrorA11y"
        private const val STEP_MS = 16L // one continuation step (~60 updates/s)
        private const val TAP_MS = 40L

        @Volatile
        var instance: AirMirrorAccessibilityService? = null
            private set

        fun isEnabled(context: Context): Boolean {
            if (instance != null) return true
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            val expected = ComponentName(context, AirMirrorAccessibilityService::class.java)
            return enabledServices.split(':').any { entry ->
                ComponentName.unflattenFromString(entry.trim()) == expected
            }
        }
    }
}
