package com.blockblast.bot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TapService : AccessibilityService() {
    companion object {
        @Volatile var instance: TapService? = null
    }

    private var cur: GestureDescription.StrokeDescription? = null
    private var cx = 0f
    private var cy = 0f

    override fun onServiceConnected() { instance = this }
    override fun onUnbind(intent: Intent?): Boolean { instance = null; return super.onUnbind(intent) }
    override fun onDestroy() { instance = null; super.onDestroy() }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    fun tap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        return send(GestureDescription.StrokeDescription(path, 0, 60))
    }

    /** Parmağı (x1,y1)'e bas, (x2,y2)'ye sürükle ve BASILI TUT. */
    fun holdStart(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long): Boolean {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val sd = GestureDescription.StrokeDescription(path, 0, ms, true)
        cur = sd
        cx = x2
        cy = y2
        val ok = send(sd)
        if (!ok) cur = null
        return ok
    }

    /** Basılı tutulan parmağı yeni noktaya kaydır (hâlâ basılı). */
    fun holdMove(x: Float, y: Float, ms: Long): Boolean {
        val s = cur ?: return false
        val ex = if (x == cx && y == cy) x + 0.5f else x
        val path = Path().apply { moveTo(cx, cy); lineTo(ex, y) }
        val sd = s.continueStroke(path, 0, ms, true)
        cur = sd
        cx = ex
        cy = y
        val ok = send(sd)
        if (!ok) cur = null
        return ok
    }

    /** Parmağı kaldır (bırak). */
    fun holdEnd(): Boolean {
        val s = cur ?: return false
        cur = null
        val path = Path().apply { moveTo(cx, cy); lineTo(cx + 1f, cy) }
        return send(s.continueStroke(path, 0, 40, false))
    }

    private fun send(sd: GestureDescription.StrokeDescription): Boolean {
        val g = GestureDescription.Builder().addStroke(sd).build()
        val latch = CountDownLatch(1)
        var ok = false
        val cb = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { ok = true; latch.countDown() }
            override fun onCancelled(gestureDescription: GestureDescription?) { latch.countDown() }
        }
        if (!dispatchGesture(g, cb, null)) return false
        latch.await(sd.duration + 1500, TimeUnit.MILLISECONDS)
        return ok
    }
}
