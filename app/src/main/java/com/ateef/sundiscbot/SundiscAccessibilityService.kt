package com.ateef.sundiscbot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class SundiscAccessibilityService : AccessibilityService() {

    companion object {
        var instance: SundiscAccessibilityService? = null
        var isScanningActive = false
        @Volatile var isAutoPlayMode = false
    }

    data class ThreatBox(val left: Float, val top: Float, val right: Float, val bottom: Float)

    private lateinit var windowManager: WindowManager
    private lateinit var controlBar: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var modeBtn: TextView
    private lateinit var recBtn: TextView
    private lateinit var barParams: WindowManager.LayoutParams

    private lateinit var guideOverlay: SundiscGuideOverlayView
    private lateinit var overlayParams: WindowManager.LayoutParams

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastStatus = ""

    private var isRecordingUi = false
    private var recordStartElapsed = 0L

    @Volatile private var isGestureRunning = false
    private var lastThrowTimeMs = 0L
    private var lastTapTimeMs = 0L

    private val gestureCallback = object : GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            isGestureRunning = false
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            isGestureRunning = false
        }
    }

    private val recTimerRunnable = object : Runnable {
        override fun run() {
            if (!isRecordingUi || !::recBtn.isInitialized) return
            val secTotal = ((SystemClock.elapsedRealtime() - recordStartElapsed) / 1000L).coerceAtLeast(0L)
            val mins = secTotal / 60L
            val secs = secTotal % 60L
            recBtn.text = String.format("⏹ %02d:%02d", mins, secs)
            mainHandler.postDelayed(this, 500L)
        }
    }

    private class SundiscGuideOverlayView(context: Context) : View(context) {
        var active = false
        var padX = -1f
        var padY = -1f
        var ctrlX = -1f
        var ctrlY = -1f
        var goalX = -1f
        var goalY = -1f
        var isPathSafe = false

        var gapCenterX = -1f
        var gapY = -1f
        var gapHalfW = 0f

        var bonusX = -1f
        var bonusY = -1f

        var threats: List<ThreatBox> = emptyList()

        private val safeCurvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF38BDF8")
            style = Paint.Style.STROKE
            strokeWidth = 8f
            strokeCap = Paint.Cap.ROUND
        }
        private val waitCurvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CCFBBF24")
            style = Paint.Style.STROKE
            strokeWidth = 6f
            strokeCap = Paint.Cap.ROUND
            pathEffect = DashPathEffect(floatArrayOf(18f, 12f), 0f)
        }
        private val goalFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#444ADE80")
            style = Paint.Style.FILL
        }
        private val goalRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#4ADE80")
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }
        private val gapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#4ADE80")
            style = Paint.Style.STROKE
            strokeWidth = 6f
            strokeCap = Paint.Cap.ROUND
        }
        private val bonusRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FACC15")
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }
        private val threatFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#33EF4444")
            style = Paint.Style.FILL
        }
        private val threatStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#EF4444")
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        private val bezierPath = Path()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!active || padX <= 0f || goalX <= 0f) return

            // 1. Highlight detected defender bots & pink walls in red
            for (t in threats) {
                canvas.drawRoundRect(RectF(t.left, t.top, t.right, t.bottom), 14f, 14f, threatFillPaint)
                canvas.drawRoundRect(RectF(t.left, t.top, t.right, t.bottom), 14f, 14f, threatStrokePaint)
            }

            // 2. Highlight open pink-wall gap with green brackets
            if (gapCenterX > 0f && gapY > 0f && gapHalfW > 10f) {
                val gl = gapCenterX - gapHalfW
                val gr = gapCenterX + gapHalfW
                canvas.drawLine(gl, gapY - 18f, gl, gapY + 18f, gapPaint)
                canvas.drawLine(gr, gapY - 18f, gr, gapY + 18f, gapPaint)
                canvas.drawLine(gl, gapY, gr, gapY, gapPaint)
            }

            // 3. Highlight yellow bonus ring
            if (bonusX > 0f && bonusY > 0f) {
                canvas.drawCircle(bonusX, bonusY, width * 0.042f, bonusRingPaint)
            }

            // 4. Draw quadratic Bezier trajectory arc from launch pad -> curve apex -> goal flag
            bezierPath.reset()
            bezierPath.moveTo(padX, padY)
            bezierPath.quadTo(ctrlX, ctrlY, goalX, goalY)
            canvas.drawPath(bezierPath, if (isPathSafe) safeCurvePaint else waitCurvePaint)

            // 5. Apex control ring & goal flag target ring
            canvas.drawCircle(ctrlX, ctrlY, 13f, dotPaint)
            val gr = width * 0.048f
            canvas.drawCircle(goalX, goalY, gr, goalFillPaint)
            canvas.drawCircle(goalX, goalY, gr, goalRingPaint)
            canvas.drawCircle(goalX, goalY, 6f, dotPaint)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        setupOverlays()
    }

    private fun setupOverlays() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        guideOverlay = SundiscGuideOverlayView(this)
        overlayParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        windowManager.addView(guideOverlay, overlayParams)

        barParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 20
            y = 128
        }

        controlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16, 8, 12, 8)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EB18181B"))
                cornerRadius = 40f
                setStroke(2, Color.parseColor("#38BDF8"))
            }
        }

        statusText = TextView(this).apply {
            text = "⠿ 60fps | READY"
            setTextColor(Color.WHITE)
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 12, 0)
        }

        modeBtn = TextView(this).apply {
            text = "✋ GUIDE"
            setTextColor(Color.BLACK)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(16, 7, 16, 7)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FBBF24"))
                cornerRadius = 28f
            }
            setOnClickListener {
                isAutoPlayMode = !isAutoPlayMode
                isGestureRunning = false
                if (isAutoPlayMode) {
                    text = "⚡ AUTO"
                    (background as GradientDrawable).setColor(Color.parseColor("#4ADE80"))
                } else {
                    text = "✋ GUIDE"
                    (background as GradientDrawable).setColor(Color.parseColor("#FBBF24"))
                }
            }
        }

        recBtn = TextView(this).apply {
            text = "⏺ REC"
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(16, 7, 16, 7)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#3F3F46"))
                cornerRadius = 28f
                setStroke(2, Color.parseColor("#EF4444"))
            }
            setOnClickListener {
                val capSvc = SundiscCaptureService.instance
                if (capSvc == null || !isScanningActive) {
                    Toast.makeText(
                        this@SundiscAccessibilityService,
                        "Pehle app se Step 2 (Start Sundisc 60FPS Bot) chalu karo!",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
                recBtn.text = "..."
                capSvc.toggleRecording()
            }
        }

        val recParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = 10 }

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        controlBar.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = barParams.x
                    initY = barParams.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    barParams.x = initX + (event.rawX - touchX).toInt()
                    barParams.y = initY + (event.rawY - touchY).toInt()
                    try { windowManager.updateViewLayout(controlBar, barParams) } catch (_: Exception) {}
                    true
                }
                else -> false
            }
        }

        controlBar.addView(statusText)
        controlBar.addView(modeBtn)
        controlBar.addView(recBtn, recParams)
        windowManager.addView(controlBar, barParams)
    }

    fun onRecordingStateChanged(recording: Boolean, badgeMessage: String? = null) {
        mainHandler.post {
            isRecordingUi = recording
            mainHandler.removeCallbacks(recTimerRunnable)
            if (!::recBtn.isInitialized) return@post
            val bg = recBtn.background as? GradientDrawable
            if (recording) {
                recordStartElapsed = SystemClock.elapsedRealtime()
                recBtn.text = "⏹ 00:00"
                bg?.setColor(Color.parseColor("#DC2626"))
                bg?.setStroke(2, Color.WHITE)
                mainHandler.postDelayed(recTimerRunnable, 500L)
            } else {
                bg?.setColor(Color.parseColor("#3F3F46"))
                bg?.setStroke(2, Color.parseColor("#EF4444"))
                if (badgeMessage != null) {
                    recBtn.text = badgeMessage
                    mainHandler.postDelayed({
                        if (!isRecordingUi && ::recBtn.isInitialized) {
                            recBtn.text = "⏺ REC"
                        }
                    }, 2200L)
                } else {
                    recBtn.text = "⏺ REC"
                }
            }
        }
    }

    fun updateFieldState(
        status: String,
        padX: Float,
        padY: Float,
        ctrlX: Float,
        ctrlY: Float,
        goalX: Float,
        goalY: Float,
        isDiscReady: Boolean,
        isPathSafe: Boolean,
        gapCenterX: Float,
        gapY: Float,
        gapHalfW: Float,
        bonusX: Float,
        bonusY: Float,
        threats: List<ThreatBox>,
        swipeMidX: Float,
        swipeMidY: Float,
        swipeEndX: Float,
        swipeEndY: Float
    ) {
        mainHandler.post {
            if (::statusText.isInitialized && status != lastStatus) {
                lastStatus = status
                statusText.text = status
            }
            if (::guideOverlay.isInitialized) {
                guideOverlay.active = true
                guideOverlay.padX = padX
                guideOverlay.padY = padY
                guideOverlay.ctrlX = ctrlX
                guideOverlay.ctrlY = ctrlY
                guideOverlay.goalX = goalX
                guideOverlay.goalY = goalY
                guideOverlay.isPathSafe = isPathSafe
                guideOverlay.gapCenterX = gapCenterX
                guideOverlay.gapY = gapY
                guideOverlay.gapHalfW = gapHalfW
                guideOverlay.bonusX = bonusX
                guideOverlay.bonusY = bonusY
                guideOverlay.threats = threats
                guideOverlay.invalidate()
            }
        }

        if (!isAutoPlayMode || !isDiscReady || !isPathSafe || isGestureRunning) return

        val now = System.currentTimeMillis()
        if (now - lastThrowTimeMs < 780L) return

        lastThrowTimeMs = now
        isGestureRunning = true

        val path = Path().apply {
            moveTo(padX, padY)
            quadTo(swipeMidX, swipeMidY, swipeEndX, swipeEndY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 165L, false)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), gestureCallback, null)
    }

    fun tapPlayAgain(x: Float, y: Float) {
        if (!isAutoPlayMode || isGestureRunning) return
        val now = System.currentTimeMillis()
        if (now - lastTapTimeMs >= 1000L) {
            lastTapTimeMs = now
            isGestureRunning = true
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 45L, false)
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), gestureCallback, null)
        }
    }

    fun clearOverlay(statusMsg: String = "⠿ 60fps | SCAN...") {
        mainHandler.post {
            if (::statusText.isInitialized && lastStatus != statusMsg) {
                lastStatus = statusMsg
                statusText.text = statusMsg
            }
            if (::guideOverlay.isInitialized && guideOverlay.active) {
                guideOverlay.active = false
                guideOverlay.invalidate()
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {
        isGestureRunning = false
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(recTimerRunnable)
        instance = null
        try {
            if (::controlBar.isInitialized) windowManager.removeView(controlBar)
            if (::guideOverlay.isInitialized) windowManager.removeView(guideOverlay)
        } catch (_: Exception) {}
    }
}
