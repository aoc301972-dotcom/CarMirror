package com.carmirror.phone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Point
import android.graphics.PointF
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import kotlin.math.hypot

/** تنفّذ لمسات شاشة السيارة على الهاتف (نقر، ضغط مطوّل، سحب، أزرار النظام). */
class TouchService : AccessibilityService() {

    private val points = ArrayList<PointF>()
    private var downTime = 0L

    override fun onServiceConnected() {
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    @Synchronized
    fun onTouch(action: Int, nx: Float, ny: Float) {
        val size = screenSize()
        val p = PointF(nx.coerceIn(0f, 1f) * (size.x - 1), ny.coerceIn(0f, 1f) * (size.y - 1))
        when (action) {
            0 -> { points.clear(); points.add(p); downTime = SystemClock.uptimeMillis() }
            2 -> if (points.isNotEmpty()) {
                val last = points.last()
                if (hypot(p.x - last.x, p.y - last.y) > 4f) points.add(p)
            }
            1 -> if (points.isNotEmpty()) { points.add(p); perform() }
        }
    }

    private fun perform() {
        val start = points.first()
        val moved = points.any { hypot(it.x - start.x, it.y - start.y) > 20f }
        val path = Path().apply {
            moveTo(start.x, start.y)
            if (moved) points.drop(1).forEach { lineTo(it.x, it.y) }
        }
        // مدة اللمسة الحقيقية: قصيرة = نقر، أكثر من نصف ثانية = ضغط مطوّل
        val duration = (SystemClock.uptimeMillis() - downTime).coerceIn(40L, 5000L)
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
            .build()
        dispatchGesture(gesture, null, null)
        points.clear()
    }

    fun onKey(key: Int) {
        when (key) {
            1 -> performGlobalAction(GLOBAL_ACTION_BACK)
            2 -> performGlobalAction(GLOBAL_ACTION_HOME)
            3 -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        }
    }

    @Suppress("DEPRECATION")
    private fun screenSize(): Point {
        val p = Point()
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealSize(p)
        return p
    }

    companion object {
        @Volatile
        var instance: TouchService? = null
    }
}
