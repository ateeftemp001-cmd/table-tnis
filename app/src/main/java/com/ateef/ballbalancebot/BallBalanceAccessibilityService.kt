package com.ateef.ballbalancebot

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
import android.os.Build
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
import kotlin.math.abs

class BallBalanceAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: BallBalanceAccessibilityService? = null
        @Volatile var isScanningActive = false
        @Volatile var isAutoPlayMode = false
        @Volatile var isHighGainMode = true
    }

    data class OverlayState(
        val active: Boolean,
        val stickX: Float,
        val ringY: Float,
        val ballRect: RectF,
        val ballCenterX: Float,
        val ringDangerLevel: Int, // 0 = blue/safe, 1 = yellow/warn, 2 = red/danger
        val fingerX: Float,
        val fingerY: Float,
        val isDragging: Boolean,
        val debugLine: String = ""
    )

    private lateinit var windowManager: WindowManager
    private lateinit var controlBar: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var modeBtn: TextView
    private lateinit var gainBtn: TextView
    private lateinit var recBtn: TextView
    private lateinit var barParams: WindowManager.LayoutParams

    private lateinit var guideOverlay: BalanceOverlayView
    private lateinit var overlayParams: WindowManager.LayoutParams

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastStatus = ""
    private var isRecordingUi = false
    private var recordStartElapsed = 0L

    // Continuous finger drag state
    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var currentFingerX = -1f
    private var currentFingerY = -1f
    @Volatile private var desiredFingerX = -1f
    @Volatile private var desiredFingerY = -1f
    @Volatile private var shouldHoldDrag = false
    private var strokeDispatchedAtMs = 0L
    private var lastPlayAgainTapMs = 0L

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

    private class BalanceOverlayView(context: Context) : View(context) {
        var state: OverlayState? = null
        private val winLoc = IntArray(2)

        private val stickLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#8838BDF8")
            style = Paint.Style.STROKE
            strokeWidth = 3f
            pathEffect = DashPathEffect(floatArrayOf(12f, 10f), 0f)
        }
        private val ballBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }
        private val ballFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val vecPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FACC15")
            style = Paint.Style.STROKE
            strokeWidth = 6f
            strokeCap = Paint.Cap.ROUND
        }
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#55FFFFFF")
            style = Paint.Style.STROKE
            strokeWidth = 5f
            strokeCap = Paint.Cap.ROUND
        }
        private val fingerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#4ADE80")
            style = Paint.Style.STROKE
            strokeWidth = 7f
        }
        private val fingerDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#EF4444")
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val s = state ?: return
            if (!s.active) return

            getLocationOnScreen(winLoc)
            canvas.save()
            canvas.translate(-winLoc[0].toFloat(), -winLoc[1].toFloat())
            val fullW = (winLoc[0] + width).toFloat()

            // Vertical center balance guide line
            canvas.drawLine(s.stickX, s.ringY - 190f, s.stickX, s.ringY + 120f, stickLinePaint)

            val accent = when (s.ringDangerLevel) {
                2 -> Color.parseColor("#EF4444")
                1 -> Color.parseColor("#FACC15")
                else -> Color.parseColor("#38BDF8")
            }

            ballFillPaint.color = Color.argb(55, Color.red(accent), Color.green(accent), Color.blue(accent))
            ballBoxPaint.color = accent
            canvas.drawRoundRect(s.ballRect, 24f, 24f, ballFillPaint)
            canvas.drawRoundRect(s.ballRect, 24f, 24f, ballBoxPaint)

            // Offset vector between ball center and stick center
            val cy = s.ballRect.centerY()
            canvas.drawLine(s.stickX, cy, s.ballCenterX, cy, vecPaint)
            canvas.drawCircle(s.ballCenterX, cy, 9f, fingerDotPaint)

            // Bottom continuous drag track & virtual finger position
            if (s.fingerX > 0f && s.fingerY > 0f) {
                canvas.drawLine(fullW * 0.20f, s.fingerY, fullW * 0.80f, s.fingerY, trackPaint)
                fingerRingPaint.color = if (s.isDragging) Color.parseColor("#4ADE80") else Color.parseColor("#FBBF24")
                canvas.drawCircle(s.fingerX, s.fingerY, 34f, fingerRingPaint)
                canvas.drawCircle(s.fingerX, s.fingerY, 11f, fingerDotPaint)
            }

            canvas.restore()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        try {
            setupOverlays()
            Toast.makeText(this, "Ball Balance Bot connected", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Overlay error: ${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }

    private fun setupOverlays() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        guideOverlay = BalanceOverlayView(this)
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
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
            x = 16
            y = 128
        }

        controlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(14, 7, 10, 7)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EB18181B"))
                cornerRadius = 40f
                setStroke(2, Color.parseColor("#38BDF8"))
            }
        }

        statusText = TextView(this).apply {
            text = "⠿ 60fps | READY"
            setTextColor(Color.WHITE)
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 10, 0)
        }

        modeBtn = TextView(this).apply {
            text = "✋ GUIDE"
            setTextColor(Color.BLACK)
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(13, 6, 13, 6)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FBBF24"))
                cornerRadius = 26f
            }
            setOnClickListener {
                isAutoPlayMode = !isAutoPlayMode
                if (!isAutoPlayMode) {
                    releaseContinuousDrag()
                    text = "✋ GUIDE"
                    (background as GradientDrawable).setColor(Color.parseColor("#FBBF24"))
                } else {
                    text = "⚡ AUTO"
                    (background as GradientDrawable).setColor(Color.parseColor("#4ADE80"))
                }
            }
        }

        gainBtn = TextView(this).apply {
            text = "🔥 SLICK+"
            setTextColor(Color.WHITE)
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(13, 6, 13, 6)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2563EB"))
                cornerRadius = 26f
            }
            setOnClickListener {
                isHighGainMode = !isHighGainMode
                if (isHighGainMode) {
                    text = "🔥 SLICK+"
                    (background as GradientDrawable).setColor(Color.parseColor("#2563EB"))
                } else {
                    text = "⚖️ NORM"
                    (background as GradientDrawable).setColor(Color.parseColor("#3F3F46"))
                }
            }
        }

        val gainParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = 8 }

        recBtn = TextView(this).apply {
            text = "⏺ REC"
            setTextColor(Color.WHITE)
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(13, 6, 13, 6)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#3F3F46"))
                cornerRadius = 26f
                setStroke(2, Color.parseColor("#EF4444"))
            }
            setOnClickListener {
                val capSvc = BallBalanceCaptureService.instance
                if (capSvc == null || !isScanningActive) {
                    Toast.makeText(
                        this@BallBalanceAccessibilityService,
                        "Open app and tap Step 2 (Start Ball Balance Bot) first!",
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
        ).apply { leftMargin = 8 }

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
        controlBar.addView(gainBtn, gainParams)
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

    fun updateOverlay(status: String, overlayState: OverlayState) {
        mainHandler.post {
            if (::statusText.isInitialized && status != lastStatus) {
                lastStatus = status
                statusText.text = status
            }
            if (::guideOverlay.isInitialized) {
                guideOverlay.state = overlayState
                guideOverlay.invalidate()
            }
        }
    }

    fun clearOverlay(status: String) {
        releaseContinuousDrag()
        mainHandler.post {
            if (::statusText.isInitialized && status != lastStatus) {
                lastStatus = status
                statusText.text = status
            }
            if (::guideOverlay.isInitialized && guideOverlay.state != null) {
                guideOverlay.state = null
                guideOverlay.invalidate()
            }
        }
    }

    /**
     * Maintains a continuous finger hold & horizontal drag at dragY so the ball is steered smoothly
     * without finger-lift jitter.
     */
    fun steerContinuousDrag(targetX: Float, dragY: Float, recenterFinger: Boolean) {
        if (!isAutoPlayMode) {
            releaseContinuousDrag()
            return
        }

        desiredFingerX = targetX
        desiredFingerY = dragY
        shouldHoldDrag = true

        mainHandler.post {
            if (!isAutoPlayMode || !shouldHoldDrag) return@post

            // Watchdog if a stroke callback was dropped by the OS
            if (activeStroke != null && (SystemClock.elapsedRealtime() - strokeDispatchedAtMs) > 220L) {
                activeStroke = null
            }

            if (activeStroke == null) {
                val startX = if (recenterFinger || currentFingerX < 0f) targetX else currentFingerX
                currentFingerX = startX
                currentFingerY = dragY
                dispatchSegment(previous = null, fromX = startX, toX = targetX, y = dragY, keepDown = true)
            }
        }
    }

    fun releaseContinuousDrag() {
        shouldHoldDrag = false
        mainHandler.post {
            val prev = activeStroke
            activeStroke = null
            if (prev != null && currentFingerX > 0f && currentFingerY > 0f) {
                try {
                    val path = Path().apply {
                        moveTo(currentFingerX, currentFingerY)
                        lineTo(currentFingerX, currentFingerY)
                    }
                    val endStroke = prev.continueStroke(path, 0L, 16L, false)
                    dispatchGesture(GestureDescription.Builder().addStroke(endStroke).build(), null, null)
                } catch (_: Exception) {}
            }
            currentFingerX = -1f
        }
    }

    private fun dispatchSegment(
        previous: GestureDescription.StrokeDescription?,
        fromX: Float,
        toX: Float,
        y: Float,
        keepDown: Boolean
    ) {
        val clampedToX = toX
        val path = Path().apply {
            moveTo(fromX, y)
            lineTo(clampedToX, y)
        }

        val stroke = try {
            if (previous == null) {
                GestureDescription.StrokeDescription(path, 0L, 24L, keepDown)
            } else {
                previous.continueStroke(path, 0L, 24L, keepDown)
            }
        } catch (_: Exception) {
            activeStroke = null
            return
        }

        activeStroke = stroke
        currentFingerX = clampedToX
        currentFingerY = y
        strokeDispatchedAtMs = SystemClock.elapsedRealtime()

        val ok = dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (activeStroke !== stroke) return
                    if (!isAutoPlayMode || !shouldHoldDrag) {
                        activeStroke = null
                        currentFingerX = -1f
                        return
                    }
                    val nextX = desiredFingerX
                    val nextY = desiredFingerY
                    if (nextX > 0f && nextY > 0f) {
                        dispatchSegment(stroke, currentFingerX, nextX, nextY, true)
                    } else {
                        activeStroke = null
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (activeStroke === stroke) {
                        activeStroke = null
                        currentFingerX = -1f
                    }
                }
            },
            null
        )

        if (!ok) {
            activeStroke = null
            currentFingerX = -1f
        }
    }

    fun tapPlayAgain(x: Float, y: Float) {
        if (!isAutoPlayMode) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPlayAgainTapMs < 1300L) return
        lastPlayAgainTapMs = now
        releaseContinuousDrag()

        mainHandler.post {
            val path = Path().apply {
                moveTo(x, y)
                lineTo(x, y + 1f)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 24L, false)
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {
        releaseContinuousDrag()
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseContinuousDrag()
        mainHandler.removeCallbacks(recTimerRunnable)
        instance = null
        try {
            if (::controlBar.isInitialized) windowManager.removeView(controlBar)
            if (::guideOverlay.isInitialized) windowManager.removeView(guideOverlay)
        } catch (_: Exception) {}
    }
}
