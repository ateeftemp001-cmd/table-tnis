package com.ateef.ballbalancebot

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val REQ_CAPTURE = 8001
    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#09090B"))
            setPadding(48, 48, 48, 48)
        }

        val title = TextView(this).apply {
            text = "Ball Balance 60FPS PD Bot"
            setTextColor(Color.WHITE)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }

        val subtitle = TextView(this).apply {
            text = "Continuous closed-loop PD stabilizer for Ball on Stick Balance Challenge"
            setTextColor(Color.parseColor("#A1A1AA"))
            textSize = 13.5f
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 36)
        }

        statusText = TextView(this).apply {
            text = "Checking Accessibility..."
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(24, 18, 24, 18)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#18181B"))
                cornerRadius = 24f
                setStroke(2, Color.parseColor("#27272A"))
            }
        }

        val accBtn = Button(this).apply {
            text = "1. Enable Accessibility Service"
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(32, 28, 32, 28)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2563EB"))
                cornerRadius = 28f
            }
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        val startBtn = Button(this).apply {
            text = "2. Start Ball Balance Bot"
            setTextColor(Color.BLACK)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(32, 28, 32, 28)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FACC15"))
                cornerRadius = 28f
            }
            setOnClickListener {
                if (!isAccessibilityEnabled()) {
                    Toast.makeText(this@MainActivity, "Pehle Step 1 mein Accessibility ON karo!", Toast.LENGTH_SHORT).show()
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    return@setOnClickListener
                }
                val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                @Suppress("DEPRECATION")
                startActivityForResult(mgr.createScreenCaptureIntent(), REQ_CAPTURE)
            }
        }

        val hintText = TextView(this).apply {
            text = "Vivo Note: Agar Accessibility greyed out ho toh Settings -> Apps -> Ball Balance Bot -> 3 dots -> Allow restricted settings on karo."
            setTextColor(Color.parseColor("#71717A"))
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, 26, 0, 0)
        }

        val p1 = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = 28 }

        val p2 = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = 20 }

        root.addView(title)
        root.addView(subtitle)
        root.addView(statusText)
        root.addView(accBtn, p1)
        root.addView(startBtn, p2)
        root.addView(hintText)
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        val enabled = isAccessibilityEnabled()
        statusText.text = if (enabled) "Accessibility: ON (Ready)" else "Accessibility: OFF (Tap Step 1)"
        statusText.setTextColor(if (enabled) Color.parseColor("#4ADE80") else Color.parseColor("#F87171"))
    }

    private fun isAccessibilityEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val list = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        return list.any { it.resolveInfo.serviceInfo.packageName == packageName }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            val svc = Intent(this, BallBalanceCaptureService::class.java).apply {
                putExtra(BallBalanceCaptureService.EXTRA_RESULT_CODE, resultCode)
                putExtra(BallBalanceCaptureService.EXTRA_RESULT_DATA, data)
            }
            startForegroundService(svc)
            moveTaskToBack(true)
        }
    }
}
