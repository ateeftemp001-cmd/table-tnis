package com.ateef.sundiscbot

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
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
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
import kotlin.math.hypot

class SundiscCaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val POLL_INTERVAL_MS = 16L   // 60 FPS
        var instance: SundiscCaptureService? = null
    }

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
    private val recCurvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF4ADE80")
        style = Paint.Style.STROKE
        strokeWidth = 6f
        strokeCap = Paint.Cap.ROUND
    }
    private val recGoalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4ADE80")
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val recThreatPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EF4444")
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }

    @Volatile private var hasOv = false
    @Volatile private var ovPadX = -1f
    @Volatile private var ovPadY = -1f
    @Volatile private var ovCtrlX = -1f
    @Volatile private var ovCtrlY = -1f
    @Volatile private var ovGoalX = -1f
    @Volatile private var ovGoalY = -1f
    @Volatile private var ovThreats: List<SundiscAccessibilityService.ThreatBox> = emptyList()

    private data class Defender(val x: Float, val y: Float, val vx: Float, val box: SundiscAccessibilityService.ThreatBox)
    private var prevDefenders: List<Defender> = emptyList()
    private var prevScanTimeMs = 0L

    private var waitStartTimeMs = 0L
    private var clearStreakFrames = 0
    private var lockedCtrlX = -1f

    private var isProcessing = false
    private var screenW = 1080
    private var screenH = 2400

    private var fpsCounter = 0
    private var fpsWindowStart = 0L
    private var measuredFps = 60

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!SundiscAccessibilityService.isScanningActive) return
            grabLatestFrame()
            workerHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        workerThread = HandlerThread("Sundisc60FpsVision", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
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
                    SundiscAccessibilityService.isScanningActive = false
                    workerHandler.removeCallbacks(pollRunnable)
                    SundiscAccessibilityService.instance?.clearOverlay("⠿ STOPPED")
                    stopSelf()
                }
            }, workerHandler)
            SundiscAccessibilityService.isScanningActive = true
            fpsWindowStart = System.currentTimeMillis()
            setupVirtualDisplay()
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
        if (isRecording || !SundiscAccessibilityService.isScanningActive) return
        try {
            val (w, h) = getRealScreenSize()
            recWidth = 720
            val rawH = (h.toFloat() * (recWidth.toFloat() / w.toFloat())).toInt()
            recHeight = ((rawH / 16) * 16).coerceAtLeast(480)

            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val fileName = "Sundisc_$stamp.mp4"

            val muxer: MediaMuxer
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/SundiscBot")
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

            SundiscAccessibilityService.instance?.onRecordingStateChanged(true)
            showToast("Recording ON (720p MP4)")
        } catch (e: Exception) {
            cleanupEncoderResources(finalizeMediaStore = false)
            isRecording = false
            SundiscAccessibilityService.instance?.onRecordingStateChanged(false, "REC ERR")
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

                if (hasOv && ovPadX > 0f && ovGoalX > 0f) {
                    val sx = recWidth.toFloat() / screenW.toFloat()
                    val sy = recHeight.toFloat() / screenH.toFloat()
                    for (t in ovThreats) {
                        canvas.drawRect(t.left * sx, t.top * sy, t.right * sx, t.bottom * sy, recThreatPaint)
                    }
                    val p = Path().apply {
                        moveTo(ovPadX * sx, ovPadY * sy)
                        quadTo(ovCtrlX * sx, ovCtrlY * sy, ovGoalX * sx, ovGoalY * sy)
                    }
                    canvas.drawPath(p, recCurvePaint)
                    canvas.drawCircle(ovGoalX * sx, ovGoalY * sy, recWidth * 0.045f, recGoalPaint)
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
        SundiscAccessibilityService.instance?.onRecordingStateChanged(false, if (hadFrames) "SAVED ✓" else "REC ERR")
        if (showToast) {
            showToast(if (hadFrames) "Saved to Movies/SundiscBot" else "No video frames captured")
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
        val channelId = "sundisc_bot_channel"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "Sundisc Patient Sniper Bot", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Sundisc 60FPS Sniper Bot Active")
            .setContentText("Pop-up gate detector + defender swept-path avoidance")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(105, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(105, notification)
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

    private fun copyStripBitmap(image: Image, w: Int, topY: Int, stripH: Int): Bitmap? {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val paddedW = rowStride / pixelStride

        val startOffset = topY * rowStride
        if (startOffset < 0 || startOffset >= buffer.capacity()) return null

        val availableBytes = buffer.capacity() - startOffset
        val safeRows = minOf(stripH, availableBytes / rowStride)
        if (safeRows <= 4) return null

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
            "SundiscDisplay", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, workerHandler
        )

        imageReader?.setOnImageAvailableListener({
            grabLatestFrame()
        }, workerHandler)

        workerHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    private fun isDiscReadyOnPad(stripBmp: Bitmap, stripTopY: Int): Boolean {
        val cx = (screenW * 0.50f).toInt()
        val cy = ((screenH * 0.72f).toInt() - stripTopY).coerceIn(10, stripBmp.height - 11)
        var purpleHits = 0
        for (dy in -24..24 step 6) {
            for (dx in -36..36 step 6) {
                val x = (cx + dx).coerceIn(0, stripBmp.width - 1)
                val y = (cy + dy).coerceIn(0, stripBmp.height - 1)
                val p = stripBmp.getPixel(x, y)
                val r = Color.red(p); val g = Color.green(p); val b = Color.blue(p)
                if (b > 175 && r in 75..155 && g in 55..135 && (b - g) > 55) {
                    purpleHits++
                }
            }
        }
        return purpleHits >= 12
    }

    private data class BarrierState(
        val anyRaisedWall: Boolean,
        val barrierY: Float,
        val blockedCols: BooleanArray,
        val colStartX: Int,
        val stepX: Int,
        val gapCenterX: Float,
        val gapHalfW: Float
    )

    /**
     * Measures vertical pink-stripe thickness per column (0.31H..0.60H):
     * - Pop-up striped gate UP: tall pink+white striped wall across the court -> all columns blocked.
     * - Pop-up striped gate DOWN: thin flat pink floor slot (< 12px) -> all columns open!
     * - Sliding striped wall: only solid wall columns are blocked while the open gap columns stay clear.
     */
    private fun analyzePinkBarrier(
        stripBmp: Bitmap,
        stripTopY: Int,
        threatsOut: MutableList<SundiscAccessibilityService.ThreatBox>
    ): BarrierState {
        val x0 = (screenW * 0.14f).toInt()
        val x1 = (screenW * 0.86f).toInt()
        val y0 = ((screenH * 0.31f).toInt() - stripTopY).coerceIn(0, stripBmp.height - 1)
        val y1 = ((screenH * 0.60f).toInt() - stripTopY).coerceIn(y0 + 1, stripBmp.height)

        val stepX = 6
        val stepY = 3
        val cols = ((x1 - x0) / stepX).coerceAtLeast(1)
        val colPinkHits = IntArray(cols)
        val colMinY = IntArray(cols) { Int.MAX_VALUE }
        val colMaxY = IntArray(cols) { -1 }

        for (y in y0 until y1 step stepY) {
            val screenY = stripTopY + y
            for (c in 0 until cols) {
                val px = x0 + c * stepX
                val p = stripBmp.getPixel(px, y)
                val r = Color.red(p); val g = Color.green(p); val b = Color.blue(p)
                // Match both vivid magenta/pink stripes and bright pink top lip
                val isPinkStripe = r > 165 && g < 115 && b > 90 && (r - g) > 65
                if (isPinkStripe) {
                    colPinkHits[c]++
                    if (screenY < colMinY[c]) colMinY[c] = screenY
                    if (screenY > colMaxY[c]) colMaxY[c] = screenY
                }
            }
        }

        // A raised barrier has >= 3 vertical pink samples (>= 9px height) in that column;
        // when the gate drops flat into the floor, height is <= 6px (0-2 samples).
        val minRaisedHeightPx = (screenH * 0.011f).toInt().coerceAtLeast(10)
        val blockedCols = BooleanArray(cols)
        var anyRaised = false
        var sumBarrierY = 0L
        var raisedCount = 0

        for (c in 0 until cols) {
            val hSpan = if (colMaxY[c] >= colMinY[c]) (colMaxY[c] - colMinY[c]) else 0
            if (colPinkHits[c] >= 3 && hSpan >= minRaisedHeightPx) {
                blockedCols[c] = true
                anyRaised = true
                sumBarrierY += (colMinY[c] + colMaxY[c]) / 2
                raisedCount++
            }
        }

        val avgBarrierY = if (raisedCount > 0) (sumBarrierY.toFloat() / raisedCount) else (screenH * 0.365f)

        // Draw red threat boxes over all raised wall segments
        var segStart = -1
        for (c in 0..cols) {
            val isBlk = if (c < cols) blockedCols[c] else false
            if (isBlk && segStart < 0) {
                segStart = c
            } else if (!isBlk && segStart >= 0) {
                if (c - segStart >= 2) {
                    var segTop = Float.MAX_VALUE
                    var segBot = 0f
                    for (k in segStart until c) {
                        if (colMinY[k] < segTop) segTop = colMinY[k].toFloat()
                        if (colMaxY[k] > segBot) segBot = colMaxY[k].toFloat()
                    }
                    threatsOut.add(
                        SundiscAccessibilityService.ThreatBox(
                            (x0 + segStart * stepX).toFloat(),
                            (segTop - 6f).coerceAtLeast(0f),
                            (x0 + c * stepX).toFloat(),
                            segBot + 6f
                        )
                    )
                }
                segStart = -1
            }
        }

        // Find widest open gap if barrier is partially open (sliding wall)
        var gapStart = -1
        var bestGapStart = -1
        var bestGapLen = 0
        for (c in 0..cols) {
            val isOpen = if (c < cols) !blockedCols[c] else false
            if (isOpen && gapStart < 0) {
                gapStart = c
            } else if (!isOpen && gapStart >= 0) {
                val len = c - gapStart
                if (len > bestGapLen) {
                    bestGapLen = len
                    bestGapStart = gapStart
                }
                gapStart = -1
            }
        }

        val hasPartialGap = anyRaised && bestGapStart >= 0 && bestGapLen >= 6
        val gapCenterX = if (hasPartialGap) (x0 + (bestGapStart + bestGapLen * 0.5f) * stepX) else -1f
        val gapHalfW = if (hasPartialGap) (bestGapLen * stepX * 0.5f) else 0f

        return BarrierState(anyRaised, avgBarrierY, blockedCols, x0, stepX, gapCenterX, gapHalfW)
    }

    private fun isXBlockedByBarrier(x: Float, barrier: BarrierState): Boolean {
        if (!barrier.anyRaisedWall) return false
        val discHalfPad = screenW * 0.045f
        val leftCol = (((x - discHalfPad) - barrier.colStartX) / barrier.stepX).toInt()
        val rightCol = (((x + discHalfPad) - barrier.colStartX) / barrier.stepX).toInt()
        for (c in leftCol..rightCol) {
            if (c in barrier.blockedCols.indices && barrier.blockedCols[c]) {
                return true
            }
        }
        return false
    }

    /**
     * Detects teal defender bots + their bright yellow circular bases and tracks horizontal velocity vx.
     */
    private fun detectDefenders(
        stripBmp: Bitmap,
        stripTopY: Int,
        nowMs: Long,
        threatsOut: MutableList<SundiscAccessibilityService.ThreatBox>
    ): List<Defender> {
        val x0 = (screenW * 0.09f).toInt()
        val x1 = (screenW * 0.91f).toInt()
        val y0 = ((screenH * 0.29f).toInt() - stripTopY).coerceIn(0, stripBmp.height - 1)
        val y1 = ((screenH * 0.66f).toInt() - stripTopY).coerceIn(y0 + 1, stripBmp.height)

        val step = 5
        val gw = (x1 - x0) / step
        val gh = (y1 - y0) / step
        if (gw <= 2 || gh <= 2) return emptyList()

        val visited = BooleanArray(gw * gh)
        val qx = IntArray(gw * gh)
        val qy = IntArray(gw * gh)
        val dt = if (prevScanTimeMs > 0L) ((nowMs - prevScanTimeMs) / 1000f).coerceIn(0.01f, 0.12f) else 0.016f
        val found = mutableListOf<Defender>()

        for (gy in 0 until gh) {
            val py = y0 + gy * step
            for (gx in 0 until gw) {
                val idx = gy * gw + gx
                if (visited[idx]) continue
                visited[idx] = true

                val p = stripBmp.getPixel(x0 + gx * step, py)
                val r = Color.red(p); val g = Color.green(p); val b = Color.blue(p)
                val isTealBot = r < 90 && g in 70..160 && b in 90..175 && (b > r + 24)
                if (!isTealBot) continue

                var head = 0; var tail = 0
                qx[tail] = gx; qy[tail] = gy; tail++
                var minGx = gx; var maxGx = gx
                var minGy = gy; var maxGy = gy
                var count = 0

                while (head < tail) {
                    val cx = qx[head]; val cy = qy[head]; head++
                    count++
                    if (cx < minGx) minGx = cx
                    if (cx > maxGx) maxGx = cx
                    if (cy < minGy) minGy = cy
                    if (cy > maxGy) maxGy = cy

                    for (dy in -1..1) {
                        val ny = cy + dy
                        if (ny !in 0 until gh) continue
                        for (dx in -1..1) {
                            val nx = cx + dx
                            if (nx !in 0 until gw) continue
                            val nIdx = ny * gw + nx
                            if (visited[nIdx]) continue
                            visited[nIdx] = true

                            val np = stripBmp.getPixel(x0 + nx * step, y0 + ny * step)
                            val nr = Color.red(np); val ng = Color.green(np); val nb = Color.blue(np)
                            if (nr < 90 && ng in 70..160 && nb in 90..175 && (nb > nr + 24)) {
                                qx[tail] = nx; qy[tail] = ny; tail++
                            }
                        }
                    }
                }

                if (count < 5) continue
                val left = (x0 + minGx * step - 12).toFloat()
                val right = (x0 + (maxGx + 1) * step + 12).toFloat()
                val top = (stripTopY + y0 + minGy * step - 16).toFloat()
                val bottom = (stripTopY + y0 + (maxGy + 1) * step + 18).toFloat()
                val cx = (left + right) * 0.5f
                val cy = (top + bottom) * 0.5f

                var vx = 0f
                val match = prevDefenders.minByOrNull { hypot(it.x - cx, it.y - cy) }
                if (match != null && hypot(match.x - cx, it.y - cy) < screenW * 0.16f) {
                    val rawVx = (cx - match.x) / dt
                    vx = match.vx * 0.35f + rawVx * 0.65f
                }

                val box = SundiscAccessibilityService.ThreatBox(left, top, right, bottom)
                threatsOut.add(box)
                found.add(Defender(cx, cy, vx, box))
            }
        }
        return found
    }

    private fun detectYellowBonusRing(stripBmp: Bitmap, stripTopY: Int): Pair<Float, Float>? {
        val x0 = (screenW * 0.20f).toInt()
        val x1 = (screenW * 0.80f).toInt()
        val y0 = ((screenH * 0.32f).toInt() - stripTopY).coerceIn(0, stripBmp.height - 1)
        val y1 = ((screenH * 0.52f).toInt() - stripTopY).coerceIn(y0 + 1, stripBmp.height)
        var sumX = 0L; var sumY = 0L; var hits = 0
        for (y in y0 until y1 step 4) {
            for (x in x0 until x1 step 4) {
                val p = stripBmp.getPixel(x, y)
                val r = Color.red(p); val g = Color.green(p); val b = Color.blue(p)
                if (r > 215 && g in 185..240 && b < 75) {
                    sumX += x
                    sumY += (stripTopY + y)
                    hits++
                }
            }
        }
        return if (hits in 10..260) (sumX.toFloat() / hits) to (sumY.toFloat() / hits) else null
    }

    private fun evalBezierX(t: Float, p0x: Float, p1x: Float, p2x: Float): Float {
        val u = 1f - t
        return u * u * p0x + 2f * u * t * p1x + t * t * p2x
    }

    private fun grabLatestFrame() {
        val reader = imageReader ?: return
        if (!SundiscAccessibilityService.isScanningActive || isProcessing) return

        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return
        isProcessing = true
        val now = System.currentTimeMillis()

        try {
            var fullRecBmp: Bitmap? = null
            if (isRecording && (now - lastRecFrameMs >= 32L)) {
                lastRecFrameMs = now
                fullRecBmp = copyStripBitmap(image, screenW, 0, screenH)
            }

            val stripTopY = (screenH * 0.22f).toInt()
            val stripH = (screenH * 0.65f).toInt()
            val stripBmp = copyStripBitmap(image, screenW, stripTopY, stripH)
            image.close()

            fpsCounter++
            if (now - fpsWindowStart >= 1000L) {
                measuredFps = fpsCounter.coerceIn(1, 60)
                fpsCounter = 0
                fpsWindowStart = now
            }

            val service = SundiscAccessibilityService.instance
            if (service == null || stripBmp == null) {
                fullRecBmp?.recycle()
                stripBmp?.recycle()
                return
            }

            val pyPlay = ((screenH * 0.835f).toInt() - stripTopY).coerceIn(0, stripBmp.height - 1)
            val pxPlay = (screenW * 0.80f).toInt()
            val playPixel = stripBmp.getPixel(pxPlay, pyPlay)
            if (Color.red(playPixel) > 225 && Color.green(playPixel) > 225 && Color.blue(playPixel) > 225) {
                service.tapPlayAgain(screenW * 0.80f, screenH * 0.835f)
            }

            val discReady = isDiscReadyOnPad(stripBmp, stripTopY)
            val threats = mutableListOf<SundiscAccessibilityService.ThreatBox>()
            val barrier = analyzePinkBarrier(stripBmp, stripTopY, threats)
            val defenders = detectDefenders(stripBmp, stripTopY, now, threats)
            val bonusRing = detectYellowBonusRing(stripBmp, stripTopY)
            stripBmp.recycle()

            prevDefenders = defenders
            prevScanTimeMs = now

            if (!discReady) {
                waitStartTimeMs = 0L
                clearStreakFrames = 0
                lockedCtrlX = -1f
            } else if (waitStartTimeMs == 0L) {
                waitStartTimeMs = now
            }

            val waitedMs = if (waitStartTimeMs > 0L) (now - waitStartTimeMs) else 0L
            val padX = screenW * 0.50f
            val padY = screenH * 0.72f
            val goalX = screenW * 0.50f
            val goalY = screenH * 0.285f
            val ctrlY = (padY + goalY) * 0.5f

            val candidateMidXs = if (waitedMs < 2600L) {
                floatArrayOf(
                    screenW * 0.50f,
                    screenW * 0.43f, screenW * 0.57f,
                    screenW * 0.36f, screenW * 0.64f
                )
            } else {
                floatArrayOf(
                    screenW * 0.50f,
                    screenW * 0.42f, screenW * 0.58f,
                    screenW * 0.34f, screenW * 0.66f,
                    screenW * 0.26f, screenW * 0.74f,
                    screenW * 0.18f, screenW * 0.82f
                )
            }

            var bestCtrlX = padX
            var bestScore = -1e9f
            var bestIsClear = false
            var blockedByGate = false

            for (candCtrlX in candidateMidXs) {
                var score = 0f
                var collision = false

                // 1. Check Pink Barrier (handles both full-width pop-up gate and partial sliding wall)
                if (barrier.anyRaisedWall) {
                    val tWall = ((padY - barrier.barrierY) / (padY - goalY)).coerceIn(0.05f, 0.95f)
                    val discXAtWall = evalBezierX(tWall, padX, candCtrlX, goalX)
                    if (isXBlockedByBarrier(discXAtWall, barrier)) {
                        collision = true
                        blockedByGate = true
                        score -= 1200f
                    } else {
                        score += 130f
                    }
                }

                // 2. Swept-corridor check against every moving Defender Bot
                for (def in defenders) {
                    val tBot = ((padY - def.y) / (padY - goalY)).coerceIn(0.05f, 0.95f)
                    val discXAtBot = evalBezierX(tBot, padX, candCtrlX, goalX)
                    val tEarly = tBot * 0.34f
                    val tLate = tBot * 0.68f
                    val xEarly = (def.x + def.vx * tEarly).coerceIn(screenW * 0.10f, screenW * 0.90f)
                    val xLate = (def.x + def.vx * tLate).coerceIn(screenW * 0.10f, screenW * 0.90f)

                    val botHalfW = ((def.box.right - def.box.left) * 0.5f) + (screenW * 0.095f)
                    val sweepMinX = minOf(def.x, xEarly, xLate) - botHalfW
                    val sweepMaxX = maxOf(def.x, xEarly, xLate) + botHalfW

                    if (discXAtBot in sweepMinX..sweepMaxX) {
                        collision = true
                        score -= 850f
                    } else {
                        val edgeDist = minOf(abs(discXAtBot - sweepMinX), abs(discXAtBot - sweepMaxX))
                        score += edgeDist.coerceAtMost(screenW * 0.25f) * 0.30f
                        // Prefer curving BEHIND a moving defender rather than in front of its velocity
                        val movingIntoCurve = def.vx * (discXAtBot - def.x)
                        if (movingIntoCurve > 0f && abs(def.vx) > screenW * 0.15f) {
                            score -= 55f
                        } else if (movingIntoCurve < 0f && abs(def.vx) > screenW * 0.15f) {
                            score += 35f
                        }
                    }
                }

                // 3. Bonus points if curve threads through the Yellow Multiplier Ring
                if (bonusRing != null) {
                    val tBonus = ((padY - bonusRing.second) / (padY - goalY)).coerceIn(0.05f, 0.95f)
                    val discXAtBonus = evalBezierX(tBonus, padX, candCtrlX, goalX)
                    val bonusDist = abs(discXAtBonus - bonusRing.first)
                    if (bonusDist < screenW * 0.055f) {
                        score += 50f
                    }
                }

                score -= abs(candCtrlX - padX) * 0.08f

                if (score > bestScore) {
                    bestScore = score
                    bestCtrlX = candCtrlX
                    bestIsClear = !collision
                }
            }

            // 3 consecutive clear frames (~50ms) locks the lane quickly once the pop-up gate drops
            if (discReady && bestIsClear) {
                if (lockedCtrlX < 0f || abs(bestCtrlX - lockedCtrlX) < screenW * 0.07f) {
                    clearStreakFrames++
                    lockedCtrlX = if (lockedCtrlX < 0f) bestCtrlX else (lockedCtrlX * 0.4f + bestCtrlX * 0.6f)
                } else {
                    clearStreakFrames = 1
                    lockedCtrlX = bestCtrlX
                }
            } else {
                clearStreakFrames = 0
                lockedCtrlX = -1f
            }

            val isVerifiedFireReady = discReady && bestIsClear && clearStreakFrames >= 3
            val activeCtrlX = if (lockedCtrlX > 0f) lockedCtrlX else bestCtrlX

            val curveDelta = activeCtrlX - padX
            val swipeMidX = (padX + curveDelta * 1.15f).coerceIn(screenW * 0.10f, screenW * 0.90f)
            val swipeMidY = screenH * 0.575f
            val swipeEndX = (padX + curveDelta * 0.52f).coerceIn(screenW * 0.18f, screenW * 0.82f)
            val swipeEndY = screenH * 0.425f

            ovPadX = padX
            ovPadY = padY
            ovCtrlX = activeCtrlX
            ovCtrlY = ctrlY
            ovGoalX = goalX
            ovGoalY = goalY
            ovThreats = threats
            hasOv = true

            if (fullRecBmp != null) {
                encodeFullFrame(fullRecBmp)
                fullRecBmp.recycle()
            }

            val status = when {
                !discReady -> "⠿ ${measuredFps}fps | FLYING..."
                isVerifiedFireReady -> "⠿ ${measuredFps}fps | CLEAR✓ FIRE"
                bestIsClear -> "⠿ ${measuredFps}fps | LOCK ${clearStreakFrames}/3"
                blockedByGate -> "⠿ ${measuredFps}fps | WAIT (GATE UP)"
                else -> "⠿ ${measuredFps}fps | WAIT (BOT LANE)"
            }

            service.updateFieldState(
                status = status,
                padX = padX,
                padY = padY,
                ctrlX = activeCtrlX,
                ctrlY = ctrlY,
                goalX = goalX,
                goalY = goalY,
                isDiscReady = discReady,
                isPathSafe = isVerifiedFireReady,
                gapCenterX = barrier.gapCenterX,
                gapY = if (barrier.gapCenterX > 0f) barrier.barrierY else -1f,
                gapHalfW = barrier.gapHalfW,
                bonusX = bonusRing?.first ?: -1f,
                bonusY = bonusRing?.second ?: -1f,
                threats = threats,
                swipeMidX = swipeMidX,
                swipeMidY = swipeMidY,
                swipeEndX = swipeEndX,
                swipeEndY = swipeEndY
            )
        } catch (_: Exception) {
            try { image.close() } catch (_: Exception) {}
        } finally {
            isProcessing = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopRecordingOnWorker(showToast = true)
        SundiscAccessibilityService.isScanningActive = false
        workerHandler.removeCallbacks(pollRunnable)
        virtualDisplay?.release()
        mediaProjection?.stop()
        workerThread.quitSafely()
        instance = null
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
