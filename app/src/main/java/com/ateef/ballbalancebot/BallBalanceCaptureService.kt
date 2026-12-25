package com.ateef.ballbalancebot

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class BallBalanceCaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val POLL_INTERVAL_MS = 10L
        @Volatile var instance: BallBalanceCaptureService? = null
    }

    private class StripData(
        val bytes: ByteArray,
        val width: Int,
        val height: Int,
        val rowStride: Int
    )

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private lateinit var workerThread: HandlerThread
    private lateinit var workerHandler: Handler
    private val mainHandler = Handler(Looper.getMainLooper())

    private var videoEncoder: MediaCodec? = null
    private var encoderInputSurface: Surface? = null
    private var mediaMuxer: MediaMuxer? = null
    private var muxerTrackIndex = -1
    private var muxerStarted = false
    private var recStartNano = 0L
    private var lastEncodedPtsUs = -1L
    private var lastRecFrameMs = 0L
    private var recWidth = 720
    private var recHeight = 1600
    private var recordingPfd: ParcelFileDescriptor? = null
    private var recordingUri: Uri? = null
    @Volatile var isRecording = false

    private val drawPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val recLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8838BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
    }
    private val recBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.5f
    }
    private val recFingerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4ADE80")
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val recDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EF4444")
        style = Paint.Style.FILL
    }
    private val recTextBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC09090B")
        style = Paint.Style.FILL
    }
    private val recTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 20f
        typeface = Typeface.DEFAULT_BOLD
    }

    @Volatile private var latestOverlay: BallBalanceAccessibilityService.OverlayState? = null

    private var isProcessing = false
    private var screenW = 1080
    private var screenH = 2400

    private var mainByteBuf = ByteArray(0)
    private var btnByteBuf = ByteArray(0)

    private var smoothStickX = -1f
    private var prevBallX = -1f
    private var prevScanTimeMs = 0L
    private var smoothVelX = 0f
    private var virtualFingerX = -1f
    private var missingBallFrames = 0

    private var fpsCounter = 0
    private var fpsWindowStart = 0L
    private var measuredFps = 60

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!BallBalanceAccessibilityService.isScanningActive) return
            grabLatestFrame()
            workerHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        workerThread = HandlerThread("BallBalance60Fps", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
        workerHandler = Handler(workerThread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startNotification()

        val code = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (code == Activity.RESULT_OK && data != null) {
            try {
                workerHandler.post { stopRecordingOnWorker(showToast = false) }
                workerHandler.removeCallbacks(pollRunnable)
                virtualDisplay?.release()
                imageReader?.close()
                mediaProjection?.stop()

                val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                mediaProjection = mgr.getMediaProjection(code, data)
                mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        stopRecordingOnWorker(showToast = true)
                        BallBalanceAccessibilityService.isScanningActive = false
                        workerHandler.removeCallbacks(pollRunnable)
                        BallBalanceAccessibilityService.instance?.clearOverlay("⠿ STOPPED")
                        stopSelf()
                    }
                }, workerHandler)
                BallBalanceAccessibilityService.isScanningActive = true
                fpsWindowStart = System.currentTimeMillis()
                setupVirtualDisplay()
            } catch (e: Exception) {
                BallBalanceAccessibilityService.instance?.clearOverlay("⠿ START ERR: ${e.javaClass.simpleName}")
                showToast("Capture start failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        return START_NOT_STICKY
    }

    fun toggleRecording() {
        workerHandler.post {
            if (isRecording) {
                stopRecordingOnWorker(showToast = true)
            } else {
                startRecordingOnWorker()
            }
        }
    }

    private fun startRecordingOnWorker() {
        if (isRecording || !BallBalanceAccessibilityService.isScanningActive) return
        try {
            val (w, h) = getRealScreenSize()
            recWidth = 720
            val rawH = (h.toFloat() * (recWidth.toFloat() / w.toFloat())).toInt()
            recHeight = ((rawH / 16) * 16).coerceAtLeast(480)

            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val fileName = "BallBalance_$stamp.mp4"

            val muxer: MediaMuxer
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/BallBalanceBot")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore insert failed")
                val pfd = contentResolver.openFileDescriptor(uri, "rw")
                    ?: throw IllegalStateException("Descriptor open failed")

                recordingUri = uri
                recordingPfd = pfd
                muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else {
                val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
                if (!dir.exists()) dir.mkdirs()
                val outFile = File(dir, fileName)
                muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, recWidth, recHeight).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 5_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }

            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface()
            encoder.start()

            videoEncoder = encoder
            encoderInputSurface = surface
            mediaMuxer = muxer
            muxerTrackIndex = -1
            muxerStarted = false
            recStartNano = System.nanoTime()
            lastEncodedPtsUs = -1L
            lastRecFrameMs = 0L
            isRecording = true

            BallBalanceAccessibilityService.instance?.onRecordingStateChanged(true)
            showToast("Recording ON (720p MP4)")
        } catch (e: Exception) {
            cleanupEncoderResources(finalizeMediaStore = false)
            isRecording = false
            BallBalanceAccessibilityService.instance?.onRecordingStateChanged(false, "REC ERR")
            showToast("Rec error: ${e.message ?: "codec"}")
        }
    }

    private fun encodeFullFrame(fullBmp: Bitmap) {
        val encoder = videoEncoder ?: return
        val surface = encoderInputSurface ?: return
        if (!isRecording) return

        try {
            val canvas = surface.lockCanvas(null)
            try {
                canvas.drawBitmap(
                    fullBmp,
                    Rect(0, 0, fullBmp.width, fullBmp.height),
                    Rect(0, 0, recWidth, recHeight),
                    drawPaint
                )

                val sx = recWidth.toFloat() / screenW.toFloat()
                val sy = recHeight.toFloat() / screenH.toFloat()
                val s = latestOverlay

                if (s != null && s.active) {
                    canvas.drawLine(s.stickX * sx, (s.ringY - 190f) * sy, s.stickX * sx, (s.ringY + 120f) * sy, recLinePaint)
                    recBoxPaint.color = when (s.ringDangerLevel) {
                        2 -> Color.parseColor("#EF4444")
                        1 -> Color.parseColor("#FACC15")
                        else -> Color.parseColor("#38BDF8")
                    }
                    canvas.drawRect(s.ballRect.left * sx, s.ballRect.top * sy, s.ballRect.right * sx, s.ballRect.bottom * sy, recBoxPaint)
                    if (s.fingerX > 0f && s.fingerY > 0f) {
                        canvas.drawCircle(s.fingerX * sx, s.fingerY * sy, 22f, recFingerPaint)
                        canvas.drawCircle(s.fingerX * sx, s.fingerY * sy, 7f, recDotPaint)
                    }
                    if (s.debugLine.isNotEmpty()) {
                        canvas.drawRoundRect(14f, 18f, recWidth - 14f, 64f, 14f, 14f, recTextBgPaint)
                        canvas.drawText(s.debugLine, 26f, 48f, recTextPaint)
                    }
                }
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
            drainEncoder(endOfStream = false)
        } catch (_: Exception) {}
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val encoder = videoEncoder ?: return
        val muxer = mediaMuxer ?: return
        val info = MediaCodec.BufferInfo()

        if (endOfStream) {
            try { encoder.signalEndOfInputStream() } catch (_: Exception) { return }
        }

        var retries = 0
        while (true) {
            val outIndex = try {
                encoder.dequeueOutputBuffer(info, if (endOfStream) 10_000L else 0L)
            } catch (_: Exception) {
                break
            }

            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) break
                retries++
                if (retries > 40) break
            } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!muxerStarted) {
                    muxerTrackIndex = muxer.addTrack(encoder.outputFormat)
                    muxer.start()
                    muxerStarted = true
                }
            } else if (outIndex >= 0) {
                val encodedData = encoder.getOutputBuffer(outIndex)
                if (encodedData != null) {
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                    if (info.size > 0 && muxerStarted && muxerTrackIndex >= 0) {
                        encodedData.position(info.offset)
                        encodedData.limit(info.offset + info.size)
                        var ptsUs = ((System.nanoTime() - recStartNano) / 1000L).coerceAtLeast(0L)
                        if (ptsUs <= lastEncodedPtsUs) ptsUs = lastEncodedPtsUs + 16_667L
                        lastEncodedPtsUs = ptsUs
                        info.presentationTimeUs = ptsUs
                        muxer.writeSampleData(muxerTrackIndex, encodedData, info)
                    }
                }
                encoder.releaseOutputBuffer(outIndex, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            }
        }
    }

    private fun stopRecordingOnWorker(showToast: Boolean) {
        if (!isRecording && videoEncoder == null) return
        isRecording = false
        try { drainEncoder(endOfStream = true) } catch (_: Exception) {}
        val hadFrames = muxerStarted && lastEncodedPtsUs > 0L
        cleanupEncoderResources(finalizeMediaStore = hadFrames)
        BallBalanceAccessibilityService.instance?.onRecordingStateChanged(false, if (hadFrames) "SAVED ✓" else "REC ERR")
        if (showToast) {
            showToast(if (hadFrames) "Saved to Movies/BallBalanceBot" else "No video frames captured")
        }
    }

    private fun cleanupEncoderResources(finalizeMediaStore: Boolean) {
        try { videoEncoder?.stop() } catch (_: Exception) {}
        try { videoEncoder?.release() } catch (_: Exception) {}
        videoEncoder = null
        try { encoderInputSurface?.release() } catch (_: Exception) {}
        encoderInputSurface = null
        try { if (muxerStarted) mediaMuxer?.stop() } catch (_: Exception) {}
        try { mediaMuxer?.release() } catch (_: Exception) {}
        mediaMuxer = null
        muxerStarted = false
        muxerTrackIndex = -1
        try { recordingPfd?.close() } catch (_: Exception) {}
        recordingPfd = null

        val uri = recordingUri
        recordingUri = null
        if (uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                if (finalizeMediaStore) {
                    val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    contentResolver.update(uri, done, null, null)
                } else {
                    contentResolver.delete(uri, null, null)
                }
            } catch (_: Exception) {}
        }
    }

    private fun showToast(msg: String) {
        mainHandler.post {
            Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun startNotification() {
        val channelId = "ball_balance_channel"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "Ball Balance 60FPS Bot", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Ball Balance PD Bot Active")
            .setContentText("Continuous closed-loop ball stabilizer running")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(108, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(108, notification)
        }
    }

    private fun getRealScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun readRowsIntoByteArray(
        image: Image,
        w: Int,
        topY: Int,
        stripH: Int,
        isMain: Boolean
    ): StripData? {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride != 4 || rowStride < w * 4) return null

        val limit = buffer.limit()
        val startOffset = topY * rowStride
        if (startOffset < 0 || startOffset >= limit) return null

        val maxPossibleRows = (limit - startOffset + (rowStride - w * 4)) / rowStride
        val safeRows = minOf(stripH, maxPossibleRows)
        if (safeRows <= 4) return null

        val readBytes = (safeRows - 1) * rowStride + w * 4
        if (startOffset + readBytes > limit) return null

        val buf = if (isMain) {
            if (mainByteBuf.size < readBytes) mainByteBuf = ByteArray(readBytes)
            mainByteBuf
        } else {
            if (btnByteBuf.size < readBytes) btnByteBuf = ByteArray(readBytes)
            btnByteBuf
        }
        buffer.position(startOffset)
        buffer.get(buf, 0, readBytes)
        return StripData(buf, w, safeRows, rowStride)
    }

    private fun copyStripBitmap(image: Image, w: Int, topY: Int, stripH: Int): Bitmap? {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride != 4 || rowStride <= 0) return null

        val paddedW = rowStride / pixelStride
        if (paddedW < w) return null

        val limit = buffer.limit()
        val startOffset = topY * rowStride
        if (startOffset < 0 || startOffset >= limit) return null

        val availableBytes = limit - startOffset
        val safeRows = minOf(stripH, availableBytes / rowStride)
        if (safeRows <= 4) return null

        val neededBytes = paddedW * safeRows * 4
        if (availableBytes < neededBytes) return null

        val stripBmp = Bitmap.createBitmap(paddedW, safeRows, Bitmap.Config.ARGB_8888)
        buffer.position(startOffset)
        stripBmp.copyPixelsFromBuffer(buffer)

        return if (paddedW == w) {
            stripBmp
        } else {
            val trimmed = Bitmap.createBitmap(stripBmp, 0, 0, w, safeRows)
            stripBmp.recycle()
            trimmed
        }
    }

    private fun setupVirtualDisplay() {
        val (w, h) = getRealScreenSize()
        screenW = w
        screenH = h
        val dpi = resources.displayMetrics.densityDpi

        imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "BallBalanceDisplay", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, workerHandler
        )

        imageReader?.setOnImageAvailableListener({
            grabLatestFrame()
        }, workerHandler)

        workerHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    private fun isBallBlue(r: Int, g: Int, b: Int): Boolean {
        return b >= 190 && r in 20..125 && g in 115..220 && (b - r) >= 75
    }

    private fun isBallYellow(r: Int, g: Int, b: Int): Boolean {
        return r >= 210 && g in 175..248 && b <= 82 && (r - b) >= 135 && (g - b) >= 100
    }

    /**
     * Calibrates the wooden stick's horizontal center from the bright yellow collar bands
     * on the pole (0.44H..0.58H), clamped around 0.50W.
     */
    private fun calibrateStickCenterX(strip: StripData, topY: Int): Float {
        val w = strip.width
        val h = strip.height
        val stride = strip.rowStride
        val bytes = strip.bytes

        val x0 = (screenW * 0.43f).toInt().coerceIn(0, w - 1)
        val x1 = (screenW * 0.57f).toInt().coerceIn(x0 + 1, w)
        val y0 = ((screenH * 0.44f).toInt() - topY).coerceIn(0, h - 1)
        val y1 = ((screenH * 0.58f).toInt() - topY).coerceIn(y0 + 1, h)

        val stepX = maxOf(3, screenW / 240)
        val stepY = maxOf(4, screenH / 400)
        var sumX = 0L
        var hits = 0

        var y = y0
        while (y < y1) {
            val rowOff = y * stride
            var x = x0
            while (x < x1) {
                val i = rowOff + x * 4
                val r = bytes[i].toInt() and 0xFF
                val g = bytes[i + 1].toInt() and 0xFF
                val b = bytes[i + 2].toInt() and 0xFF
                if (r >= 205 && g in 165..235 && b <= 75 && (r - b) >= 140) {
                    sumX += x
                    hits++
                }
                x += stepX
            }
            y += stepY
        }

        val defaultX = screenW * 0.50f
        if (hits >= 12) {
            val rawX = (sumX.toFloat() / hits).coerceIn(screenW * 0.475f, screenW * 0.525f)
            smoothStickX = if (smoothStickX < 0f) rawX else (smoothStickX * 0.85f + rawX * 0.15f)
        } else if (smoothStickX < 0f) {
            smoothStickX = defaultX
        }
        return smoothStickX
    }

    /**
     * Checks the top target ring color (0.324H..0.362H) to detect Blue (0), Yellow (1), or Red (2) danger.
     */
    private fun detectRingDanger(strip: StripData, topY: Int, stickX: Float): Int {
        val w = strip.width
        val h = strip.height
        val stride = strip.rowStride
        val bytes = strip.bytes

        val x0 = (stickX - screenW * 0.115f).toInt().coerceIn(0, w - 1)
        val x1 = (stickX + screenW * 0.115f).toInt().coerceIn(x0 + 1, w)
        val y0 = ((screenH * 0.324f).toInt() - topY).coerceIn(0, h - 1)
        val y1 = ((screenH * 0.362f).toInt() - topY).coerceIn(y0 + 1, h)

        val stepX = maxOf(3, screenW / 220)
        val stepY = maxOf(2, screenH / 800)
        var redHits = 0
        var yellowHits = 0
        var blueHits = 0

        var y = y0
        while (y < y1) {
            val rowOff = y * stride
            var x = x0
            while (x < x1) {
                val i = rowOff + x * 4
                val r = bytes[i].toInt() and 0xFF
                val g = bytes[i + 1].toInt() and 0xFF
                val b = bytes[i + 2].toInt() and 0xFF
                when {
                    r >= 185 && g < 95 && b < 95 && (r - g) >= 95 -> redHits++
                    r >= 200 && g in 160..240 && b < 80 && (r - b) >= 130 -> yellowHits++
                    b >= 175 && r < 110 && (b - r) >= 70 -> blueHits++
                }
                x += stepX
            }
            y += stepY
        }

        return when {
            redHits >= 12 -> 2
            yellowHits >= 14 && yellowHits > blueHits -> 1
            else -> 0
        }
    }

    /**
     * Tracks the blue-and-yellow striped balance ball in 0.205H..0.320H.
     * Returns (ballCenterX, minX, maxX, topScreenY, botScreenY) or null if the ball has fallen off / Game Over.
     */
    private fun findBalanceBall(strip: StripData, topY: Int): FloatArray? {
        val w = strip.width
        val h = strip.height
        val stride = strip.rowStride
        val bytes = strip.bytes

        val x0 = (screenW * 0.18f).toInt().coerceIn(0, w - 1)
        val x1 = (screenW * 0.82f).toInt().coerceIn(x0 + 1, w)
        val y0 = ((screenH * 0.205f).toInt() - topY).coerceIn(0, h - 1)
        val y1 = ((screenH * 0.320f).toInt() - topY).coerceIn(y0 + 1, h)

        val stepX = maxOf(3, screenW / 270)
        val stepY = maxOf(3, screenH / 640)

        var blueHits = 0
        var weightedSumX = 0.0
        var totalWeight = 0.0
        var minX = Int.MAX_VALUE
        var maxX = -1
        var minY = Int.MAX_VALUE
        var maxY = -1

        var y = y0
        while (y < y1) {
            val rowOff = y * stride
            var x = x0
            while (x < x1) {
                val i = rowOff + x * 4
                val r = bytes[i].toInt() and 0xFF
                val g = bytes[i + 1].toInt() and 0xFF
                val b = bytes[i + 2].toInt() and 0xFF
                if (isBallBlue(r, g, b)) {
                    blueHits++
                    weightedSumX += x * 1.4
                    totalWeight += 1.4
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                } else if (isBallYellow(r, g, b)) {
                    weightedSumX += x * 1.0
                    totalWeight += 1.0
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
                x += stepX
            }
            y += stepY
        }

        // Require actual blue ball panels so beige floor/crates never false-trigger when ball drops
        val minBlueNeeded = maxOf(14, (screenW * screenH) / 110000)
        if (blueHits < minBlueNeeded || maxX <= minX || maxY <= minY) return null

        val cx = (weightedSumX / totalWeight).toFloat()
        return floatArrayOf(
            cx,
            minX.toFloat(),
            maxX.toFloat(),
            (topY + minY).toFloat(),
            (topY + maxY).toFloat()
        )
    }

    /**
     * Checks for the white 'Play again' button at (0.80W, 0.835H) on the Round Complete screen.
     */
    private fun isPlayAgainVisible(btnStrip: StripData, btnTopY: Int): Boolean {
        val w = btnStrip.width
        val h = btnStrip.height
        val stride = btnStrip.rowStride
        val bytes = btnStrip.bytes

        val x0 = (screenW * 0.72f).toInt().coerceIn(0, w - 1)
        val x1 = (screenW * 0.89f).toInt().coerceIn(x0 + 1, w)
        val y0 = ((screenH * 0.822f).toInt() - btnTopY).coerceIn(0, h - 1)
        val y1 = ((screenH * 0.848f).toInt() - btnTopY).coerceIn(y0 + 1, h)

        var whiteHits = 0
        var total = 0
        var y = y0
        while (y < y1) {
            val rowOff = y * stride
            var x = x0
            while (x < x1) {
                total++
                val i = rowOff + x * 4
                val r = bytes[i].toInt() and 0xFF
                val g = bytes[i + 1].toInt() and 0xFF
                val b = bytes[i + 2].toInt() and 0xFF
                if (r > 235 && g > 235 && b > 235) whiteHits++
                x += 6
            }
            y += 4
        }
        return total > 0 && whiteHits.toFloat() / total >= 0.45f
    }

    private fun grabLatestFrame() {
        val reader = imageReader ?: return
        if (!BallBalanceAccessibilityService.isScanningActive || isProcessing) return

        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return
        isProcessing = true
        var imageClosed = false
        val now = System.currentTimeMillis()
        var fullRecBmp: Bitmap? = null

        try {
            val mainTopY = (screenH * 0.19f).toInt()
            val mainH = (screenH * 0.42f).toInt().coerceAtMost(screenH - mainTopY)
            val mainStrip = readRowsIntoByteArray(image, screenW, mainTopY, mainH, isMain = true)

            val btnTopY = (screenH * 0.80f).toInt()
            val btnH = (screenH * 0.08f).toInt().coerceAtMost(screenH - btnTopY)
            val btnStrip = readRowsIntoByteArray(image, screenW, btnTopY, btnH, isMain = false)

            if (isRecording && (now - lastRecFrameMs >= 32L)) {
                lastRecFrameMs = now
                fullRecBmp = copyStripBitmap(image, screenW, 0, screenH)
            }

            image.close()
            imageClosed = true

            fpsCounter++
            if (now - fpsWindowStart >= 1000L) {
                measuredFps = fpsCounter.coerceIn(1, 60)
                fpsCounter = 0
                fpsWindowStart = now
            }

            val service = BallBalanceAccessibilityService.instance ?: return
            if (mainStrip == null) {
                service.clearOverlay("⠿ ${measuredFps}fps | FRAME NULL")
                return
            }

            val stickX = calibrateStickCenterX(mainStrip, mainTopY)
            val ringDanger = detectRingDanger(mainStrip, mainTopY, stickX)
            val ball = findBalanceBall(mainStrip, mainTopY)

            if (ball == null) {
                missingBallFrames++
                prevBallX = -1f
                smoothVelX = 0f
                virtualFingerX = -1f
                latestOverlay = null

                if (missingBallFrames >= 3) {
                    service.releaseContinuousDrag()
                }

                if (btnStrip != null && isPlayAgainVisible(btnStrip, btnTopY)) {
                    service.clearOverlay("⠿ ${measuredFps}fps | ROUND END → RETRY")
                    service.tapPlayAgain(screenW * 0.80f, screenH * 0.835f)
                } else {
                    service.clearOverlay("⠿ ${measuredFps}fps | WAIT BALL...")
                }

                if (fullRecBmp != null) encodeFullFrame(fullRecBmp)
                return
            }

            missingBallFrames = 0
            val ballX = ball[0]
            val ballRect = RectF(
                ball[1] - 8f,
                ball[3] - 6f,
                ball[2] + 8f,
                ball[4] + 6f
            )

            // Compute smoothed horizontal velocity (px/s)
            val dtSec = if (prevScanTimeMs > 0L) ((now - prevScanTimeMs) / 1000f).coerceIn(0.008f, 0.080f) else 0.016f
            if (prevBallX > 0f) {
                val rawVel = (ballX - prevBallX) / dtSec
                smoothVelX = smoothVelX * 0.42f + rawVel * 0.58f
            } else {
                smoothVelX = 0f
            }
            prevBallX = ballX
            prevScanTimeMs = now

            // PD Closed-Loop Control:
            // Ball left of stick (ballX < stickX -> errorX > 0) -> steer finger RIGHT (+)
            // Ball right of stick (ballX > stickX -> errorX < 0) -> steer finger LEFT (-)
            val errorX = stickX - ballX
            val deadzonePx = screenW * 0.004f
            val effError = if (abs(errorX) < deadzonePx) 0f else errorX

            val slickBoost = if (BallBalanceAccessibilityService.isHighGainMode) 1.32f else 1.0f
            val dangerBoost = when (ringDanger) {
                2 -> 1.45f
                1 -> 1.20f
                else -> 1.0f
            }
            val kp = 0.72f * slickBoost * dangerBoost
            val kd = 0.115f * slickBoost * dangerBoost

            val controlDeltaPx = (effError * kp) - (smoothVelX * kd)
            val maxStepPx = screenW * 0.095f
            val clampedDelta = controlDeltaPx.coerceIn(-maxStepPx, maxStepPx)

            val minFingerX = screenW * 0.16f
            val maxFingerX = screenW * 0.84f
            val dragY = screenH * 0.79f

            if (virtualFingerX < 0f) {
                virtualFingerX = screenW * 0.50f
            }

            // Re-center virtual finger if it nears edge while ball is safely balanced
            var recenter = false
            if ((virtualFingerX < screenW * 0.22f || virtualFingerX > screenW * 0.78f) &&
                abs(errorX) < screenW * 0.025f &&
                ringDanger == 0
            ) {
                virtualFingerX = screenW * 0.50f
                recenter = true
            } else {
                virtualFingerX = (virtualFingerX + clampedDelta).coerceIn(minFingerX, maxFingerX)
            }

            // Dispatch continuous drag FIRST before UI redraw / video encoding
            service.steerContinuousDrag(virtualFingerX, dragY, recenter)

            val errPct = ((errorX / screenW) * 100f).toInt()
            val dirTag = when {
                clampedDelta > 6f -> "→R"
                clampedDelta < -6f -> "←L"
                else -> "HOLD"
            }
            val dangerTag = when (ringDanger) {
                2 -> "RED!"
                1 -> "WARN"
                else -> "SAFE"
            }
            val dbgLine = "${measuredFps}fps | E:${if (errPct >= 0) "+$errPct" else "$errPct"} $dangerTag $dirTag"

            val ovState = BallBalanceAccessibilityService.OverlayState(
                active = true,
                stickX = stickX,
                ringY = screenH * 0.343f,
                ballRect = ballRect,
                ballCenterX = ballX,
                ringDangerLevel = ringDanger,
                fingerX = virtualFingerX,
                fingerY = dragY,
                isDragging = BallBalanceAccessibilityService.isAutoPlayMode,
                debugLine = dbgLine
            )
            latestOverlay = ovState
            service.updateOverlay("⠿ $dbgLine", ovState)

            if (fullRecBmp != null) encodeFullFrame(fullRecBmp)
        } catch (e: Exception) {
            BallBalanceAccessibilityService.instance?.clearOverlay("⠿ ERR: ${e.javaClass.simpleName}")
        } finally {
            if (!imageClosed) {
                try { image.close() } catch (_: Exception) {}
            }
            fullRecBmp?.recycle()
            isProcessing = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopRecordingOnWorker(showToast = true)
        BallBalanceAccessibilityService.isScanningActive = false
        workerHandler.removeCallbacks(pollRunnable)
        virtualDisplay?.release()
        mediaProjection?.stop()
        workerThread.quitSafely()
        instance = null
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
